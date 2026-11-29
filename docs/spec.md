# Project Specification: Resilient Payment & Order State Machine Engine (`resilient-payment-fsm`)

## 1. Project Context & Background
I am building an open-source, production-grade Java showcase repository for a **Hong Kong FinTech / Investment Banking Java VP interview**.
The project models a mission-critical **Offline Retail POS & Aggregated Payment Gateway System** (inspired by a real-world architecture serving 5,000+ retail stores transitioning from pure offline cash/POS to online aggregated QR payments under unstable network conditions).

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
All incoming triggers (Payment Webhook Callback, Scheduled Polling Worker, POS Manual Cancel, Manager Force Close, POS Item Partial Refund) must **NEVER** update the database directly. They must pass through a strict 5-layer defense pipeline:

0. **Layer 0: Gateway Security Perimeter (Webhook Signature & Anti-Replay Verification)**
   * **Cryptographic Signature Check**: All external payment callbacks (`PAY_SUCCESS`, `PAY_FAILED`, `REFUND_CALLBACK_SUCCESS`, `REFUND_CALLBACK_FAILED`) must first verify the payload signature (HMAC-SHA256 / RSA2 over canonicalized sorted parameters) using `MessageDigest.isEqual()` (constant-time comparison against timing attacks). Invalid signatures are immediately rejected (`401 Unauthorized`) with a security alert before touching Redis or MySQL.
   * **Anti-Replay Timestamp Window**: Reject webhook payloads whose `timestamp` deviates from server UTC time by more than ±5 minutes.
1. **Layer 1: Lock-Free Pre-filtering (Redis Atomic Lua / `SETNX` Fail-Fast)**
   * **Request Idempotency**: Intercept accidental POS double-clicks using a frontend-generated `requestId` (`SET idempotency:{requestId} 1 NX EX 300`).
   * **Reverse-Flow Sliding Window Cooldown**: Strictly scoped to **refund endpoints only** (never blocks forward order creation). Prevent accidental duplicate refunds after modal re-opens using a 10-second sliding window (`SET cooldown:refund:{orderId}:{itemId}:{qty} 1 NX EX 10` unless `force=true`).
2. **Layer 2: Custom Lua-Based Single-Granularity Distributed Lock**
   * **No Redisson, No nested locks**.
   * **Atomic Acquire & Safe Release via Lua**:
     * **Acquire**: `SET lockKey ownerUUID NX PX ttlMillis` (with lightweight bounded spin-retry on contention).
     * **Safe Release (Lua Script)**: `if redis.call('get', KEYS) == ARGV then return redis.call('del', KEYS) else return 0 end` — strictly prevents Thread A from accidentally deleting Thread B's lock after a GC pause or timeout.
   * **Lock Granularity Isolation**:
     * **Order-level lock (`lock:order:{orderId}`)**: Used for payment confirmation, payment failure, manual order cancellation, manager force close, and abnormal auto-refunds.
     * **Item-level lock (`lock:order_item:{itemId}`)**: Used for post-payment partial refunds (only allowed when the parent order is already in `PAID` or `PARTIAL_REFUNDED` terminal state, eliminating cross-granularity deadlocks).
3. **Layer 3: Lightweight O(1) Table-Driven FSM Engine (Inside Short Local ACID Transaction)**
   * **O(1) Lookup**: `Map<State, Map<Event, List<Transition<Aggregate, Event, Context>>>>`.
   * **Guard Conditions (`Predicate<Context>`)**: Validate business invariants before transition (e.g., verify `callbackAmount == orderAmount` on payment success; verify `hasManagerAuth == true` on `FORCE_CLOSE`).
   * **Fine-Grained DB CAS Optimistic Locking**:
     * Order lifecycle transitions update `t_order` via `WHERE id = ? AND status = ? AND version = ?`.
     * Partial item refunds deduct `refundable_qty` directly on `t_order_item` (`WHERE id = ? AND refundable_qty >= ? AND version = ?`) to eliminate cross-item row contention, while idempotently updating `t_order.status` from `PAID` to `PARTIAL_REFUNDED` at initiation. The order only reaches `FULL_REFUNDED` after `REFUND_CALLBACK_SUCCESS` confirms the refund and every item on the order has `refundable_qty = 0` (see rule 11); initiation never assumes settlement.
   * **Transactional Outbox Pattern**: Persist external gateway tasks into `t_outbox_event` (`status = 'PENDING'`, `task_type = 'REFUND' | 'STATUS_CHECK'`, `retry_count = 0`, `next_retry_at = NOW() + 10 seconds`) within the **exact same local DB transaction**, then release the Redis Lua lock immediately (<20ms lock hold time). The delayed `next_retry_at` guarantees the real-time `afterCommit` channel gets the first attempt before the sweep can interfere.
4. **Layer 4: Clean Dual-Channel Outbox Delivery (`afterCommit` Real-Time + Delayed Sweep)**
   * **Channel 1 (`afterCommit` Real-Time Dispatch — Happy Path)**: Register `TransactionSynchronizationManager.afterCommit()` inside the transaction. Immediately upon commit, dispatch the task to an async executor to call the external payment gateway (passing the unique `refund_id` as gateway idempotency key). On success, simply update `status = 'SENT'`; on failure/crash, leave it untouched as `PENDING` (no intermediate `PROCESSING` lock contention).
   * **Channel 2 (Delayed Fallback Sweep)**: A scheduled background worker sweeps only `PENDING` records whose `next_retry_at <= NOW()` (`WHERE status = 'PENDING' AND next_retry_at <= NOW()`). New tasks are therefore first eligible 10 seconds after commit, leaving the `afterCommit` channel room to succeed. Each failed attempt increments `retry_count` and sets `next_retry_at = NOW() + MIN(baseDelay * 2^retry_count, maxBackoff)` with `baseDelay = 10s`, relying on gateway-side `refund_id` idempotency for end-to-end safety.
   * **Retry Exhaustion (`MAX_RETRY_COUNT = 6`)**: `OutboxProcessor` defines a hard constant `MAX_RETRY_COUNT = 6`, giving backoff steps of 10s → 20s → 40s → 80s → 160s → 320s (about 10 minutes of transient network turbulence). When the sweeper finds `retry_count >= MAX_RETRY_COUNT` and the task is still unsent, it marks the outbox record `DEAD_LETTER` and branches on `task_type` without adding any new order state:
     * `REFUND`: raise `REFUND_FAILED_EXHAUSTED` against the aggregate, driving the order into `REFUND_MANUAL_REQUIRED`.
     * `STATUS_CHECK`: keep the order in `FORCE_CLOSED` with `need_reconcile = true` untouched, and raise a P1 reconciliation alert so the T+1 automated settlement report performs the offline write-off.

---

## 4. Exhaustive State Transition Matrix Requirements (12 Complete Rules)
Implement these clean, non-ambiguous state transitions covering every forward, reverse, outage, and terminal exit path:

1. **Normal Payment Success**:
   * `PAYING` + `PAY_SUCCESS` (Guard: `amountMatch == true`) -> `PAID` (Action: Update channel TxID, refresh Redis read-cache).
2. **Fraud / Amount Tampering Detection**:
   * `PAYING` + `PAY_SUCCESS` (Guard: `amountMatch == false`) -> `AMOUNT_MISMATCH` (Action: Freeze order, log critical security alert).
3. **Duplicate Success Idempotency**:
   * `PAID` + `PAY_SUCCESS` -> `PAID` (Action: **Idempotent ignore**, handle duplicate Push/Pull race).
4. **Normal Payment Failure**:
   * `PAYING` + `PAY_FAILED` -> `PAY_FAILED` (Action: Record failure reason code, release reserved inventory).
5. **Malicious / Out-of-Order Failure After Success**:
   * `PAID` / `PARTIAL_REFUNDED` / `FULL_REFUNDED` + `PAY_FAILED` -> **Keep Current State** (Action: **Reject backward transition**, log high-priority security/anomaly alert against replay attacks or gateway out-of-order bugs).
6. **Graceful Manual Order Cancellation (CP - Consistency First)**:
   * `PAYING` + `MANUAL_CANCEL` -> `CLOSED` (Action: Synchronously double-check/cancel with gateway API; if gateway reports already `PAID`, abort cancel and transition to `PAID` instead; otherwise release inventory).
7. **Break-Glass Force Close (AP - Availability First During Gateway Outage/Offline)**:
   * `PAYING` + `FORCE_CLOSE` (Guard: `hasManagerOverrideToken == true || isMaxTimeoutBreached == true`) -> `FORCE_CLOSED` (Action: **Bypass external gateway API call** to prevent POS freeze; immediately release inventory locally, flag `need_reconcile = true`, and enqueue an outbox record with `task_type = 'STATUS_CHECK'`, `next_retry_at = NOW() + 10s`).
8. **Immutability Against Force Close After Paid**:
   * `PAID` / `PARTIAL_REFUNDED` / `FULL_REFUNDED` + `FORCE_CLOSE` -> **Reject Transition** (Action: Throw business exception; paid orders cannot be force-closed and must go through formal refund).
9. **Late Payment Success After Cancel, Failure, or Force Close (Auto-Reversal)**:
   * `CLOSED` or `PAY_FAILED` or `FORCE_CLOSED` + `PAY_SUCCESS` -> `ABNORMAL_REFUNDING` (Action: **Critical Edge Case** - Order was closed/failed/force-closed locally right before a late payment callback arrived or a deferred `STATUS_CHECK` found it paid; automatically enqueue an outbox record with `task_type = 'REFUND'` for full-amount zero-loss reversal).
10. **Strict Post-Payment Item Partial Refund Initiation**:
    * **Precondition**: Only allowed when parent order is already in `PAID` or `PARTIAL_REFUNDED` state (rejects `APPLY_ITEM_REFUND` if order is still `PAYING`).
    * `PAID` / `PARTIAL_REFUNDED` + `APPLY_ITEM_REFUND` (Guard: `item.refundableQty >= applyQty`) -> `PARTIAL_REFUNDED` immediately (optimistic on initiation, so the POS never shows `PAID` while a refund is in flight; the final `FULL_REFUNDED` decision is deferred to rule 11) (Action: Under `lock:order_item:{itemId}`, create `t_refund_order` with unique `request_id`, CAS-deduct `t_order_item.refundable_qty`, and enqueue an outbox record with `task_type = 'REFUND'`).
11. **Refund Settlement Callback Closure (`REFUND_CALLBACK_SUCCESS`)**:
    * `ABNORMAL_REFUNDING` + `REFUND_CALLBACK_SUCCESS` -> `FULL_REFUNDED` (Action: Mark `t_refund_order` as `REFUND_SUCCESS`, close the abnormal reversal loop).
    * `PAID` / `PARTIAL_REFUNDED` + `REFUND_CALLBACK_SUCCESS` (Guard: `totalRemainingRefundableQty == 0`) -> `FULL_REFUNDED` (Action: Mark `t_refund_order` as `REFUND_SUCCESS`, finalize the order as fully refunded).
    * `PAID` / `PARTIAL_REFUNDED` + `REFUND_CALLBACK_SUCCESS` (Guard: `totalRemainingRefundableQty > 0`) -> `PARTIAL_REFUNDED` (Action: Mark `t_refund_order` as `REFUND_SUCCESS`).
    * `ABNORMAL_REFUNDING` / `PARTIAL_REFUNDED` + `REFUND_CALLBACK_FAILED` -> **Keep Current State** (Action: Record the channel failure reason code on `t_refund_order`, reset the outbox record to `status = 'PENDING'` and recompute `next_retry_at` with exponential backoff, handing it back to the sweep queue; on reaching `MAX_RETRY_COUNT = 6`, fall through to rule 12).
12. **Abnormal Refund Exhausted Exit (`REFUND_FAILED_EXHAUSTED`)**:
    * `ABNORMAL_REFUNDING` / `PARTIAL_REFUNDED` + `REFUND_FAILED_EXHAUSTED` -> `REFUND_MANUAL_REQUIRED` (Action: When `OutboxFallbackSweeper` observes `retry_count >= MAX_RETRY_COUNT`, mark the outbox record `DEAD_LETTER` and raise a P1 financial operations alert, freezing the long-account record for manual T+1 intervention).
