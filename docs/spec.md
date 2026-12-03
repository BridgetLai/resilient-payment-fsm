# Project Specification: Resilient Payment & Order State Machine Engine (`resilient-payment-fsm`)

> **Local deviations from upstream.** This file tracks the upstream specification plus the
> deviations ratified by this repository. Each deviation is tagged inline and listed below.
> When syncing a new upstream revision, diff it against this file, re-apply these deltas, and
> re-run the checks in [test-traceability.md](test-traceability.md).
>
> | Rule | Upstream behaviour | Local behaviour | Invariant |
> | --- | --- | --- | --- |
> | 4a | Keeps inventory reserved for a same-order retry. | Releases the basket guard and inventory immediately; retry creates a new order with the same `basketId`; the system cleanup close runs asynchronously. | [INV-5](invariants.md) |
> | 4b | `RETRY_PAYMENT` moves `PAY_FAILED` back to `PAYING`. | The row is retained for specification parity; this gateway profile never emits `RETRY_PAYMENT`. | [INV-4](invariants.md) |
>
> Upstream baseline: `d5e3cca` (2026-12-01). Other deviations are recorded in design §8 and
> [invariants.md](invariants.md).

---

## 1. Project Context & Background
This repository is an open-source, production-grade Java reference implementation of a mission-critical **Offline Retail POS & Aggregated Payment Gateway System** (inspired by a real-world architecture serving 5,000+ retail stores transitioning from pure offline cash/POS to online aggregated QR payments under unstable network conditions).

The core focus of this repository is **NOT** basic CRUD, but solving **cryptographic webhook security, high-concurrency race conditions, strict idempotency, distributed state transitions, gateway-outage circuit breaking (`FORCE_CLOSE`), out-of-order gateway messages, and zero-financial-loss consistency**.

---

## 2. Tech Stack & Engineering Standards
* **Language & Framework**: Java 21, Spring Boot 3.3+
* **Persistence**: MySQL 8.0, Spring Data JPA or MyBatis-Plus (must support explicit optimistic locking & native SQL CAS updates)
* **Distributed Coordination (Zero-Redisson)**: Native `StringRedisTemplate` + **Custom Atomic Lua Scripts** (demonstrating low-level Redis primitives, owner-token safe unlock, and lock-free `SETNX` idempotency without third-party lock library bloat).
* **Security**: Standard Java `javax.crypto.Mac` (HMAC-SHA256) / `java.security.Signature` (SHA256withRSA) with constant-time digest comparison (`MessageDigest.isEqual`) to prevent timing attacks.
* **Testing**: JUnit 5, Testcontainers (MySQL + Redis), `ExecutorService` + `CountDownLatch` for multi-threaded concurrency race tests.
* **Code Style**: Clean Architecture, SOLID principles, strict English comments, and comprehensive Javadocs.

---

## 3. Core Architecture & 5-Layer Defense Pipeline
All incoming triggers (Payment Webhook Callback, Scheduled Polling Worker, POS Manual Cancel, Manager Force Close, POS Item Partial Refund, Payment Retry, Reconciliation Outcome) must **NEVER** update the database directly. They must pass through a strict 5-layer defense pipeline:

0. **Layer 0: Gateway Security Perimeter (Webhook Signature & Anti-Replay Verification)**
   * **Cryptographic Signature Check**: All external payment callbacks (`PAY_SUCCESS`, `PAY_FAILED`, `REFUND_CALLBACK_SUCCESS`, `REFUND_CALLBACK_FAILED`) must first verify the payload signature (HMAC-SHA256 / RSA2 over canonicalized sorted parameters) using `MessageDigest.isEqual()` (constant-time comparison against timing attacks). Invalid signatures are immediately rejected (`401 Unauthorized`) with a security alert before touching Redis or MySQL.
   * **Anti-Replay Timestamp Window**: Reject webhook payloads whose `timestamp` deviates from server UTC time by more than ±5 minutes.
1. **Layer 1: Lock-Free Pre-filtering (Redis Atomic Lua / `SETNX` Fail-Fast)**
   * **Request Idempotency**: Intercept accidental POS double-clicks using a frontend-generated `requestId` (`SET idempotency:{requestId} 1 NX EX 300`). Every payment attempt, including `RETRY_PAYMENT`, uses a fresh `requestId`.
   * **Reverse-Flow Sliding Window Cooldown**: Strictly scoped to **refund endpoints only** (never blocks forward order creation). Prevent accidental duplicate refunds after modal re-opens using a 10-second sliding window (`SET cooldown:refund:{orderId}:{itemId}:{qty} 1 NX EX 10` unless `force=true`).
2. **Layer 2: Custom Lua-Based Single-Granularity Distributed Lock**
   * **No Redisson, No nested locks**.
   * **Atomic Acquire & Safe Release via Lua**:
     * **Acquire**: `SET lockKey ownerUUID NX PX ttlMillis` (with lightweight bounded spin-retry on contention).
     * **Safe Release (Lua Script)**: `if redis.call('get', KEYS) == ARGV then return redis.call('del', KEYS) else return 0 end` — strictly prevents Thread A from accidentally deleting Thread B's lock after a GC pause or timeout.
   * **Lock Granularity Isolation**:
     * **Order-level lock (`lock:order:{orderId}`)**: Used for payment confirmation, payment failure, payment retry, expiry, manual order cancellation, manager force close, reconciliation outcomes, and abnormal auto-refunds.
     * **Item-level lock (`lock:order_item:{itemId}`)**: Used for post-payment partial refunds. Only allowed when the parent order is `PAID`, `PARTIAL_REFUNDED`, or `REFUNDING`. `REFUNDING` already means "a refund is in flight", so a second item refund can join without a cross-granularity deadlock; a full refund never re-enters `PAID`.
3. **Layer 3: Lightweight O(1) Table-Driven FSM Engine (Inside Short Local ACID Transaction)**
   * **O(1) Lookup**: `Map<State, Map<Event, List<Transition<Aggregate, Event, Context>>>>`.
   * **Guard Conditions (`Predicate<Context>`)**: Validate business invariants before transition:
     * `PAY_SUCCESS`: `paidAmount == orderAmount` **and** currency, merchant, and order identifiers all match. A numeric match alone is not enough.
     * `FORCE_CLOSE`: `hasManagerOverrideToken == true`. Normal expiry is never handled by force close; it uses `EXPIRE`.
     * `APPLY_ITEM_REFUND`: `applyQty > 0`, `item.refundableQty >= applyQty`, **and** `item.refundableAmount >= refundAmount`.
     * `REFUND_CALLBACK_SUCCESS`: the callback `refund_id` matches an in-flight refund order and the settled amount equals the requested amount.
     * `FULL_REFUNDED`: no refund order is still in flight, cumulative settled refund amount equals `paidAmount`, and every item has `refundable_qty = 0`.
   * **Paid-Amount Allocation**: on `PAY_SUCCESS`, allocate `paidAmount` across items pro-rata after order-level discounts, so that `sum(item.refundableAmount) == paidAmount`. Refunds are guarded by **quantity and money**, otherwise promotions and price adjustments produce over-refunds or under-refunds.
   * **Fine-Grained DB CAS Optimistic Locking**:
     * Order lifecycle transitions update `t_order` via `WHERE id = ? AND status = ? AND version = ?`.
     * Partial item refunds deduct `refundable_qty` **and** `refundable_amount` on `t_order_item` (`WHERE id = ? AND refundable_qty >= ? AND refundable_amount >= ? AND version = ?`) to eliminate cross-item row contention, while idempotently updating `t_order.status` from `PAID` or `PARTIAL_REFUNDED` to `REFUNDING` at initiation.
     * Refund initiation never assumes settlement. The order reaches `FULL_REFUNDED` only after every `t_refund_order` row is settled and the cumulative settled amount equals `paidAmount` (rules 13 and 15).
   * **Global Idempotent Absorption**: an event whose fact is already reflected in the current state (duplicate `PAY_SUCCESS` with the same channel TxID, duplicate `PAY_FAILED`, duplicate `REFUND_CALLBACK_SUCCESS` for an already settled refund, any callback while in `REFUND_MANUAL_REQUIRED`) returns `200 OK`, records an audit entry, and does **not** move the order state (subordinate refund rows may still be marked settled). Only genuinely contradictory events raise alerts. A duplicate callback must never produce a 5xx, otherwise the gateway keeps retrying for hours.
   * **Transactional Outbox Pattern**: Persist external gateway tasks into `t_outbox_event` (`status = 'PENDING'`, `task_type = 'REFUND' | 'STATUS_CHECK'`, `retry_count = 0`, `next_retry_at = NOW() + 10 seconds`) within the **exact same local DB transaction**, then release the Redis Lua lock immediately (<20ms lock hold time). The delayed `next_retry_at` guarantees the real-time `afterCommit` channel gets the first attempt before the sweep can interfere.
4. **Layer 4: Clean Multi-Channel Outbox Delivery (`afterCommit` Real-Time + Delayed Sweep + Stale Scanner)**
   * **Channel 1 (`afterCommit` Real-Time Dispatch — Happy Path)**: Register `TransactionSynchronizationManager.afterCommit()` inside the transaction. Immediately upon commit, dispatch the task to an async executor to call the external payment gateway (passing the unique `refund_id` as gateway idempotency key). On success, simply update `status = 'SENT'`; on failure/crash, leave it untouched as `PENDING` (no intermediate `PROCESSING` lock contention).
   * **Channel 2 (Delayed Fallback Sweep)**: A scheduled background worker sweeps only `PENDING` records whose `next_retry_at <= NOW()` (`WHERE status = 'PENDING' AND next_retry_at <= NOW()`). New tasks are therefore first eligible 10 seconds after commit, leaving the `afterCommit` channel room to succeed. Each failed attempt increments `retry_count` and sets `next_retry_at = NOW() + MIN(baseDelay * 2^retry_count, maxBackoff)` with `baseDelay = 10s`, relying on gateway-side `refund_id` idempotency for end-to-end safety.
   * **Channel 3 (Stale Payment Scanner)**: A scheduled worker scans orders whose payment is still open — `PAYING` older than `payment_timeout` and `PAY_FAILED` older than `pay_failed_retry_window` — and raises an `EXPIRE` event through the normal pipeline. `EXPIRE` first queries the gateway: a confirmed unpaid result releases inventory and moves to `EXPIRED`; an unreachable gateway moves to `EXPIRED` with `need_reconcile = true` and enqueues a `STATUS_CHECK` outbox record; a paid result re-enters rules 1 and 2. This is the only way a lost callback or a dead POS terminal is recovered.
   * **Retry Exhaustion (`MAX_RETRY_COUNT = 6`)**: `OutboxProcessor` defines a hard constant `MAX_RETRY_COUNT = 6`, giving backoff steps of 10s → 20s → 40s → 80s → 160s → 320s (about 10 minutes of transient network turbulence). When the sweeper finds `retry_count >= MAX_RETRY_COUNT` and the task is still unsent, it marks the outbox record `DEAD_LETTER` and branches on `task_type` without inventing a new order state:
     * `REFUND`: raise `REFUND_FAILED_EXHAUSTED` against the aggregate, driving `REFUNDING` or `ABNORMAL_REFUNDING` into `REFUND_MANUAL_REQUIRED`.
     * `STATUS_CHECK`: keep `FORCE_CLOSED` or `EXPIRED` in place with `need_reconcile = true`; if the check belongs to a stale `PAYING`, transition it to `EXPIRED` with `need_reconcile = true`. Mark the outbox record `DEAD_LETTER` and raise a P1 reconciliation alert so the T+1 automated settlement report performs the offline write-off.
   * **Non-Retryable Rejections**: a gateway rejection that cannot succeed on retry (refund window elapsed, original transaction not found, insufficient merchant balance, policy rejection) is raised as `REFUND_REJECTED` and goes straight to `REFUND_MANUAL_REQUIRED`. It must not consume the six retries.

---

## 4. Exhaustive State Transition Matrix Requirements (16 Complete Rules)
Implement these clean, non-ambiguous state transitions covering every forward, reverse, outage, expiry, refund, reconciliation, and terminal exit path. Every accepted transition is a row in the transition matrix in [state-machine.md](state-machine.md).

1. **Normal Payment Success**:
   * `PAYING` + `PAY_SUCCESS` (Guard: `amountMatch == true`, including currency and merchant/order identifiers) -> `PAID` (Action: persist the actual `paidAmount` and channel TxID, allocate `paidAmount` across items pro-rata, refresh Redis read-cache).
2. **Fraud / Amount Tampering Detection**:
   * `PAYING` + `PAY_SUCCESS` (Guard: `amountMatch == false`) -> `AMOUNT_MISMATCH` (Action: Freeze order and inventory, persist the actual `paidAmount`, log critical security alert). This is a frozen state, **not** a terminal one; it exits only through rule 11.
3. **Duplicate Success Idempotency**:
   * `PAID`, `AMOUNT_MISMATCH`, `ABNORMAL_REFUNDING`, `REFUNDING`, `PARTIAL_REFUNDED`, `FULL_REFUNDED`, `REFUND_MANUAL_REQUIRED` + `PAY_SUCCESS` -> **Keep Current State** (Action: idempotent no-op, audit log).
   * `PAID` + `PAY_SUCCESS` carrying a **different** channel TxID is a duplicate payment, not a duplicate callback: keep `PAID`, raise a P1 duplicate-charge alert, and refund the second transaction manually. Never silently absorb it.
4. **Payment Failure and Retry Window**:
   * `PAYING` + `PAY_FAILED` -> `PAY_FAILED` (Action: record failure reason code; release the basket guard and inventory immediately; enqueue the asynchronous system cleanup close). The customer retries by creating a new order with the same `basketId`; the failed order is terminal and is never reused. **Local deviation: INV-5** — upstream kept inventory reserved for a same-order retry.
   * `PAY_FAILED` + `RETRY_PAYMENT` (Guard: inside `pay_failed_retry_window` and attempts < max) -> `PAYING` (Action: start a new gateway attempt with a fresh `requestId`). **Local deviation: INV-4** — this row is retained for specification parity only; this gateway profile never emits `RETRY_PAYMENT` (see [invariants.md](invariants.md)).
   * `PAY_FAILED` + `EXPIRE` (Guard: retry window elapsed) -> `EXPIRED` (Action: release inventory; set `need_reconcile = true` and enqueue `STATUS_CHECK` if the gateway is unreachable).
5. **Graceful Manual Order Cancellation (CP - Consistency First)**:
   * `PAYING` or `PAY_FAILED` + `MANUAL_CANCEL` (Guard: gateway confirms unpaid) -> `CLOSED` (Action: release inventory).
   * `PAYING` or `PAY_FAILED` + `MANUAL_CANCEL` (Guard: gateway reports `PAID` and `amountMatch == true`) -> `PAID`.
   * `PAYING` or `PAY_FAILED` + `MANUAL_CANCEL` (Guard: gateway reports `PAID` and `amountMatch == false`) -> `AMOUNT_MISMATCH` (Action: freeze and alert, same as rule 2).
   * `PAYING` or `PAY_FAILED` + `MANUAL_CANCEL` (Guard: gateway unreachable or times out) -> **Keep the current state** (Action: no state change, return a retryable error; the operator retries or escalates to `FORCE_CLOSE`). Never declare `CLOSED` without a confirmed unpaid result.
6. **Payment Expiry (Lost Callback / Abandoned QR / Dead Terminal)**:
   * `PAYING` + `EXPIRE` (Guard: `payment_timeout` elapsed, gateway confirms unpaid) -> `EXPIRED` (Action: release inventory).
   * `PAYING` + `EXPIRE` (Guard: timeout elapsed, gateway unreachable) -> `EXPIRED` (Action: release inventory locally, set `need_reconcile = true`, enqueue `STATUS_CHECK`).
   * `PAYING` + `EXPIRE` (Guard: gateway reports paid) -> `PAID` or `AMOUNT_MISMATCH` per rules 1 and 2.
7. **Break-Glass Force Close (AP - Availability First During Gateway Outage)**:
   * `PAYING` + `FORCE_CLOSE` (Guard: `hasManagerOverrideToken == true`) -> `FORCE_CLOSED` (Action: **Bypass external gateway API call** to prevent POS freeze; immediately release inventory locally, flag `need_reconcile = true`, and enqueue an outbox record with `task_type = 'STATUS_CHECK'`, `next_retry_at = NOW() + 10s`). Normal timeouts use `EXPIRE` and must not be recorded as force closes.
8. **Immutability Against Force Close After Payment**:
   * `PAID`, `REFUNDING`, `PARTIAL_REFUNDED`, `FULL_REFUNDED`, `AMOUNT_MISMATCH` + `FORCE_CLOSE` -> **Reject Transition** (Action: throw business exception; captured money must be resolved through refund or reconciliation, never through a close).
   * `PAID`, `REFUNDING`, `PARTIAL_REFUNDED`, `FULL_REFUNDED` + `PAY_FAILED` -> **Keep Current State** (Action: reject the backward transition, log a high-priority anomaly alert against replay attacks or gateway out-of-order bugs).
9. **Idempotent Failure Repeats**:
   * `PAY_FAILED`, `CLOSED`, `EXPIRED`, `FORCE_CLOSED`, `REFUND_MANUAL_REQUIRED` + `PAY_FAILED` -> **Keep Current State** (Action: idempotent no-op, audit log; no anomaly alert because the fact is already recorded).
10. **Late Payment After Cancel, Failure, Expiry, or Force Close (Auto-Reversal)**:
    * `CLOSED`, `EXPIRED`, `PAY_FAILED`, `FORCE_CLOSED` + `PAY_SUCCESS` -> `ABNORMAL_REFUNDING` (Action: **Critical Edge Case** — record the actual `paidAmount`, clear `need_reconcile` if set, release any inventory still reserved, and enqueue an outbox record with `task_type = 'REFUND'` for a full refund of the **actual paid amount**, not the order amount). Duplicate `PAY_SUCCESS` while already `ABNORMAL_REFUNDING` is absorbed by rule 3.
11. **Amount Mismatch Resolution**:
    * `AMOUNT_MISMATCH` + `RESOLVE_MISMATCH` (Guard: risk/operations approval recorded) -> `ABNORMAL_REFUNDING` (Action: release inventory and enqueue a full refund of the actual `paidAmount`; link the approval to the audit trail).
12. **Strict Post-Payment Item Refund Initiation**:
    * **Precondition**: only allowed when the parent order is `PAID`, `PARTIAL_REFUNDED`, or `REFUNDING` (rejects `APPLY_ITEM_REFUND` for `PAYING`, `AMOUNT_MISMATCH`, `ABNORMAL_REFUNDING`, and all closed/terminal states).
    * `PAID` / `PARTIAL_REFUNDED` / `REFUNDING` + `APPLY_ITEM_REFUND` (Guard: `applyQty > 0`, `item.refundableQty >= applyQty`, `item.refundableAmount >= refundAmount`) -> `REFUNDING` (Action: under `lock:order_item:{itemId}`, create `t_refund_order` with a unique `request_id`, CAS-deduct `refundable_qty` and `refundable_amount`, set `t_order.status = REFUNDING`, and enqueue an outbox record with `task_type = 'REFUND'`). A refund covering **all** remaining units also enters `REFUNDING`; `FULL_REFUNDED` is decided only by settlement in rule 13, never by initiation.
13. **Refund Settlement Callback Closure (`REFUND_CALLBACK_SUCCESS`)**:
    * `REFUNDING` + `REFUND_CALLBACK_SUCCESS` (Guard: `refund_id` matches an in-flight refund and the amount matches the requested amount) -> mark `t_refund_order` as `REFUND_SUCCESS`, then:
      * other refund orders still in flight -> `REFUNDING` (stay; do not report partial completion while work is pending);
      * no in-flight refund, `totalSettledRefundAmount == paidAmount`, and every item `refundable_qty == 0` -> `FULL_REFUNDED`;
      * no in-flight refund and `0 < totalSettledRefundAmount < paidAmount` -> `PARTIAL_REFUNDED`;
      * no in-flight refund but quantity and money invariants disagree -> `REFUND_MANUAL_REQUIRED` with a P1 invariant alert.
    * `ABNORMAL_REFUNDING` + `REFUND_CALLBACK_SUCCESS` (Guard: settled amount equals the actual `paidAmount`) -> `FULL_REFUNDED` (Action: close the abnormal reversal loop).
    * `PAID`, `PARTIAL_REFUNDED`, `FULL_REFUNDED` + `REFUND_CALLBACK_SUCCESS` for an already settled refund -> idempotent no-op. A callback with an unknown `refund_id` or a mismatched amount changes no state, is stored for replay, and raises a P1 alert.
14. **Refund Retry, Non-Retryable Rejection, and Exhaustion**:
    * `REFUNDING` / `ABNORMAL_REFUNDING` + `REFUND_CALLBACK_FAILED` (retryable) -> **Keep Current State** (Action: record the channel failure code on `t_refund_order`, reset the outbox record to `PENDING`, recompute `next_retry_at` with exponential backoff).
    * `REFUNDING` / `ABNORMAL_REFUNDING` + `REFUND_REJECTED` (non-retryable: refund window elapsed, original transaction not found, insufficient merchant balance, policy rejection) -> `REFUND_MANUAL_REQUIRED` (Action: record the rejection code, mark the outbox record `DEAD_LETTER`, raise a P1 alert; do not consume retries).
    * `REFUNDING` / `ABNORMAL_REFUNDING` + `REFUND_FAILED_EXHAUSTED` (Guard: `retry_count >= MAX_RETRY_COUNT`) -> `REFUND_MANUAL_REQUIRED` (Action: mark the outbox record `DEAD_LETTER`, raise a P1 financial operations alert).
15. **Manual Refund Resolution**:
    * `REFUND_MANUAL_REQUIRED` + `REFUND_CALLBACK_SUCCESS` -> **Keep `REFUND_MANUAL_REQUIRED`** (Action: record the settlement on `t_refund_order`, notify operations; the manual freeze is released only by the explicit resolution event).
    * `REFUND_MANUAL_REQUIRED` + `MANUAL_REFUND_RESOLVED` with outcome `REFUND_COMPLETED` (Guard: an operator has confirmed every refund order is settled) -> `FULL_REFUNDED` when `totalSettledRefundAmount == paidAmount`, otherwise `PARTIAL_REFUNDED` (Action: record operator id and resolution note).
    * `REFUND_MANUAL_REQUIRED` + `MANUAL_REFUND_RESOLVED` with outcome `WRITTEN_OFF` -> **Keep `REFUND_MANUAL_REQUIRED`** (Action: require finance approval, persist `write_off_amount` as a ledger adjustment; the order stays terminal for reporting).
16. **Reconciliation Lifecycle**:
    * `PAYING` + `STATUS_CHECK` (Guard: paid and `amountMatch == true`) -> `PAID`; (Guard: paid and mismatch) -> `AMOUNT_MISMATCH`; (Guard: unpaid or gateway-closed) -> `EXPIRED`.
    * `FORCE_CLOSED` / `EXPIRED` + `STATUS_CHECK` (Guard: paid) -> `ABNORMAL_REFUNDING` (Action: clear `need_reconcile`, enqueue a full refund of the actual paid amount).
    * `FORCE_CLOSED` / `EXPIRED` + `RECONCILE_CONFIRMED_UNPAID` -> **Keep Current State** (Action: clear `need_reconcile`; inventory was already released).
    * `PAYING` / `FORCE_CLOSED` / `EXPIRED` + `STATUS_CHECK` exhausted (`retry_count >= MAX_RETRY_COUNT`) -> `PAYING` becomes `EXPIRED` with `need_reconcile = true`; `FORCE_CLOSED` and `EXPIRED` keep their state with `need_reconcile = true`; in all cases mark the outbox record `DEAD_LETTER` and raise a P1 reconciliation alert for T+1 offline write-off.
