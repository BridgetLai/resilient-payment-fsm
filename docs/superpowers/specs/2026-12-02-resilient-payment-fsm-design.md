# Design: Resilient Payment FSM — Implementation

Status: proposed
Date: 2026-12-02
Related: [spec.md](../../spec.md), [state-machine.md](../../state-machine.md)

## 1. Intent

Turn the completed specification into a production-grade Java reference implementation. The
repository is an open-source demonstrator: the code itself is the deliverable, so clarity,
traceability from rule to test, and explicit handling of failure modes matter as much as
behaviour.

Success means:

- Every accepted, rejected, and no-op row in the transition matrix is implemented and covered by
  a named test.
- All five defence layers, both lock granularities, and all three outbox channels are real code,
  not interfaces with TODO bodies.
- The full scenario set (normal payment, mismatch, failure/re-collection, cancel, expiry, force
  close, late payment, partial refund, refund failure/rejection/exhaustion, manual resolution,
  reconciliation) runs end to end against real MySQL 8 and Redis 7 containers.
- `./mvnw verify` is green from a clean checkout with Docker available.

## 2. Goals, non-goals, anti-goals

### Goals

- Java 21 / Spring Boot 3.3.5, single Maven module, English comments and Javadoc.
- Pure domain model and a table-driven `O(1)` FSM independent of Spring.
- MySQL 8 persistence with schema migrations and native CAS updates.
- Redis 7 primitives only: `SET NX PX`, Lua safe release, `SET NX EX` idempotency and cooldown.
- Transactional outbox with after-commit real-time dispatch, delayed sweep, stale scanner,
  exponential backoff, and `DEAD_LETTER` branching by `task_type`.
- HMAC-SHA256 and RSA2 webhook verification with constant-time comparison and a ±5 minute replay
  window.
- REST adapters for POS, manager, operations, and gateway callback triggers.
- Deterministic fake gateway for tests and local demos.
- Multi-threaded race tests for idempotency, lock ownership, and CAS contention.

### Non-goals

- Integrating a real payment provider SDK or credentials.
- Production deployment manifests, horizontal scaling, or multi-region design.
- A user interface or a full identity/authorisation system.
- Load or performance benchmarking beyond correctness under concurrency.
- Backfilling historical data or migration from a legacy system.

### Anti-goals

- A rejected or contradictory event must never change order state silently.
- A duplicate callback must never return 5xx or cause an endless gateway retry loop.
- Money state must never move without a matching CAS update and a durable audit record.
- No business logic in controllers, and no Redisson or hidden retry library.
- No transition may rely on "it cannot happen" assumptions when the spec defines the behaviour.

## 3. Constraints

- Existing scaffold: `PaymentFsmApplication`, Testcontainers smoke test, `application.yml`,
  `docker-compose.yml`. Build on them; do not replace structure gratuitously.
- `spring.jpa.hibernate.ddl-auto` stays `none`; schema is owned by migrations.
- The specification is the source of truth. A genuine contradiction between `spec.md` and
  `state-machine.md` stops work and is raised with the partner before code changes.
- Redis is the only distributed coordination mechanism; MySQL remains the source of truth.

## 4. Approach

Three approaches were considered:

- **A. Rule-driven vertical slices (chosen).** Build the pure FSM and its acceptance matrix first,
  then persistence, Redis defences, services, outbox, and HTTP adapters. Each slice ends green.
- **B. Bottom-up by architecture layer.** Schema → repositories → Redis → FSM → services. Defers
  domain discovery until late and risks reworking persistence and APIs.
- **C. Walking skeleton first.** Define all packages and interfaces, then fill them in. Defers
  meaningful tests and freezes APIs before FSM semantics settle.

A was chosen because the repository's value is rule-level traceability, and it keeps every layer
testable in isolation before integration.

## 5. Implementation design

### 5.1 Package layout

```
com.resilientpay.payment
├── domain
│   ├── order      OrderAggregate, OrderItemSnapshot, OrderState
│   ├── refund     RefundOrderSnapshot, RefundState
│   ├── event      OrderEvent, RefundOutcome, ManualResolution
│   └── context    TransitionContext and guard input records
├── fsm            Transition, TransitionTable, FsmEngine, TransitionDecision, Outcome
├── persistence
│   ├── entity     OrderEntity, OrderItemEntity, RefundOrderEntity, OutboxEventEntity, AuditLogEntity
│   ├── repository Spring Data repositories, including native CAS updates
│   └── mapper     Entity ↔ domain snapshots
├── security       WebhookCanonicalizer, SignatureVerifier, HmacSha256Verifier, Rsa2Verifier,
│                  ReplayGuard, WebhookVerificationService
├── redis          RedisKeys, DistributedLock, LuaScripts, IdempotencyFilter, RefundCooldownFilter
├── gateway        PaymentGatewayClient, FakePaymentGateway, GatewayResult records
├── service        PaymentPipeline, PaymentService, RefundService, ExpiryService,
│                  ReconciliationService, ForceCloseService, OrderQueryService, OutboxService,
│                  InventoryService, InventoryReconciler
├── outbox         OutboxProcessor, AfterCommitDispatcher, OutboxSweeper, StalePaymentScanner,
│                  InventoryCommandProcessor
├── web            controllers, request/response DTOs, GlobalExceptionHandler
└── config         SchedulingConfig, AsyncConfig, ClockConfig, GatewayConfig, SecurityProperties
```

### 5.2 FSM engine

- `FsmEngine` holds `Map<OrderState, Map<OrderEvent, List<Transition>>>`. Lookup is O(1) in states
  and events; each list is a short ordered guard chain.
- `Transition` = source state, event, guard `Predicate<TransitionContext>`, `Outcome`
  (`MOVE`, `SAME_STATE`, `REJECT`), target state (`null` for non-moves), and an action set.
- The first transition whose guard passes decides. If none passes on a state/event pair that has
  a registered transition, the engine returns a rejected decision with a typed reason, never a
  silent no-op.
- Truly undefined (state, event) pairs return `UNSUPPORTED`.
- Same-state transitions carry a semantic kind so the service can distinguish idempotent
  absorption, anomaly alerting, retryable gateway uncertainty, and alert-on-duplicate-payment.
- Action enums (`ALLOCATE_PAID_AMOUNT`, `CONSUME_INVENTORY`, `RELEASE_INVENTORY`,
  `ENQUEUE_REFUND`, `ENQUEUE_STATUS_CHECK`, `RAISE_ALERT`, `NULL` no-op, …) are executed by the
  service after a successful CAS, never inside the guard or the table.
- Guards are pure functions over a `TransitionContext` containing order snapshot, refund
  snapshots, event payload, gateway observation, `Clock`, and policy settings.
- Allocation semantics: normal `PAY_SUCCESS` allocates `paidAmount` across items pro-rata.
  Abnormal refunds (rules 10–11) are order-level: they do not allocate item amounts, create a
  `t_refund_order` with `item_id = null` and `refunded_qty = 0`, and settle by comparing the
  cumulative settled amount with `paidAmount`. Items therefore remain at `refundable_qty = 0`,
  which satisfies the `FULL_REFUNDED` invariant. `refundable_qty` and `refundable_amount` are
  initialised to 0 and are only populated by the normal allocation; `MANUAL_REFUND_RESOLVED` on
  an abnormal refund compares the settled total with `paidAmount` only, while item quantity
  invariants apply only to normal item refunds.
- **Inventory semantics.** Order creation reserves against the local store pool in the same local
  transaction and writes a `RESERVE` inventory command. `PAY_SUCCESS` consumes the reservation;
  `CLOSED`, `EXPIRED`, and `FORCE_CLOSED` release it; `AMOUNT_MISMATCH` keeps it frozen until
  `RESOLVE_MISMATCH`; late payment releases any still-reserved units before refunding. Downstream
  propagation is asynchronous and never runs inside the payment lock or the Layer 3 transaction.
- **State versus observation.** `state` is the local persisted `t_order.status` and selects the
  FSM row; it is not the gateway's view. `timeoutElapsed` is a boolean computed by the injected
  `Clock` against the order deadline, not a state. `observation` is a gateway snapshot taken
  before lock acquisition (`PAID`, `UNPAID`, `GATEWAY_CLOSED`, `UNREACHABLE`) and is only a guard
  input; guards never perform I/O. `amountMatch` is derived by comparing the observation with the
  local order's amount, currency, merchant, and order identifier. A disagreement between local
  state and observation is exactly what the abnormal paths (late payment, amount mismatch,
  reconciliation) detect.

### 5.3 Persistence

Flyway migration `V1__schema.sql` creates:

- `t_order` — business key `order_no`, `merchant_id`, `store_id`, `basket_id`, currency,
  `order_amount`, nullable `paid_amount`, `channel_tx_id`, `status`, `version`,
  `need_reconcile`, `gateway_closed`, timeout/deadline timestamps, audit columns. `channel_tx_id`
  is written from the synchronous submission response and is unique per order; one local order
  maps to exactly one gateway transaction. `gateway_closed` records whether the gateway transaction
  is confirmed closed; it is for audit and reconciliation, not a basket-release gate.
- `t_order_item` — `order_id`, sku, qty, unit price, `refundable_qty`, `refundable_amount`,
  `version`.
- `t_refund_order` — unique `refund_id` (gateway idempotency key), `order_id`, nullable `item_id`
  for full/abnormal refunds, requested and settled amounts, refunded qty, `status`, failure code,
  `version`.
- `t_outbox_event` — aggregate type/id, `task_type`, JSON payload, `status`, `retry_count`,
  `next_retry_at`, `last_error`, `version`.
- `t_audit_log` — aggregate, event, from/to state, outcome, actor, JSON detail, timestamp.
- `t_webhook_callback` — received callbacks, verification result, processing outcome, raw payload,
  replay marker; stores unknown/mismatched refund callbacks for replay as required by rule 13.
- `t_store_inventory` — `store_id`, `sku`, `allocated_qty`, `online_hold_qty`, `pos_hold_qty`,
  `safety_stock`, `version`. The store allocation is the authority for in-store reservations;
  online holds are visible locally so the POS can apply the conflict policy without calling the
  central service.
- `t_inventory_reservation` — `order_id`, `item_id`, sku, quantity, status
  (`RESERVED` / `CONSUMED` / `RELEASED`), `shortfall_qty`, `version`. One row per order item.
- `t_inventory_command` — `order_id`, `item_id`, command type (`RESERVE` / `CONSUME` /
  `RELEASE`), idempotency key, status (`PENDING` / `SENT` / `DEAD_LETTER`), `retry_count`,
  `next_retry_at`, `last_error`, `version`. This is the inventory outbox for downstream
  propagation; it is separate from the gateway outbox.

CAS strategy:

- Order again update: `UPDATE t_order SET ... , version = version + 1 WHERE id = ? AND status = ?
  AND version = ?`.
- Item refund deduction: `UPDATE t_order_item SET refundable_qty = refundable_qty - ?,
  refundable_amount = refundable_amount - ?, version = version + 1 WHERE id = ?
  AND refundable_qty >= ? AND refundable_amount >= ? AND version = ?`.
- Store reservation: `UPDATE t_store_inventory SET pos_hold_qty = pos_hold_qty + ?,
  version = version + 1 WHERE store_id = ? AND sku = ?
  AND allocated_qty - online_hold_qty - pos_hold_qty >= ?`.
- A zero-row update maps to a retryable `OptimisticLockConflict`; callers re-read once and let the
  FSM decide again (state may have changed). A zero-row store reservation is either retried or, for
  an online-hold shortfall under `PHYSICAL_PRIORITY`, recorded as a shortfall instead of blocking
  the sale.

JPA entities are persistence-only. Domain snapshots are immutable records built by mappers, so the
FSM stays framework-free. Repositories may use Spring Data derived queries for reads and
`@Query(nativeQuery = true)` `@Modifying` methods for CAS writes.

#### 5.3.1 Inventory policy: local store pool with non-blocking reservation

Inventory is shared with online sales, so a reservation is a real business commitment. It must not,
however, put the central inventory service on the POS hot path.

- Each store holds a per-SKU allocation in `t_store_inventory`: `allocated_qty`, `online_hold_qty`
  (units promised to online orders), `pos_hold_qty` (active checkout holds), and `safety_stock`.
  `safety_stock` is withheld from online availability, not from the POS; the POS reserves against
  `allocated_qty - online_hold_qty - pos_hold_qty`.
- Order creation reserves locally, in the same transaction as the order insert, using the store CAS
  above. The reservation is synchronous and atomic for the store but depends only on the local
  database, never on the central inventory service.
- Default conflict policy is `PHYSICAL_PRIORITY`: when the customer has the goods in hand and the
  only shortfall is against `online_hold_qty`, the sale proceeds. The override path increments
  `pos_hold_qty` without the availability predicate and records `shortfall_qty`; it also raises an
  `ONLINE_ALLOCATION_SHORTFALL` event. The fulfilment system re-sources, substitutes, or refunds
  the online order, which is outside this repository. A shortfall caused by another active POS
  hold or by an exhausted store allocation is rejected with `INSUFFICIENT_STORE_STOCK`; staff may
  retry or escalate.
- `PAY_SUCCESS` moves the reservation to `CONSUMED`. `CLOSED`, `EXPIRED`, and `FORCE_CLOSED` move
  it to `RELEASED`. `AMOUNT_MISMATCH` leaves it `RESERVED` (frozen) until `RESOLVE_MISMATCH`.
  A definitive `PAY_FAILED` releases the reservation and unblocks the basket immediately. Its
  system cleanup close runs asynchronously and only records `gateway_closed`; a late payment
  releases any still-reserved units before the refund.
- Every local change inserts a `t_inventory_command` row (`RESERVE`, `CONSUME`, `RELEASE`) with
  idempotency key `(orderId, itemId, action)`. After-commit dispatch and a sweeper deliver it to
  the central inventory system with exponential backoff; failures stay `PENDING` with alerts, and
  exhausted commands become `DEAD_LETTER`.
- Reservations are short-lived: order expiry releases them, and a reaper handles orphan
  `RESERVED` rows whose order is terminal, idempotently.
- A daily reconciler compares local store pools and reservations with central inventory and online
  holds. Discrepancies and shortfalls raise P1/ops tasks; online-order re-sourcing and refunds are
  outside this repository.
- The spec's `RELEASE_INVENTORY` and "freeze inventory" actions are therefore real. Return-to-stock
  after a refund is out of scope.

### 5.4 Pipeline and transaction boundaries

**Order creation.** `POST /api/pos/orders` runs a local transaction: run the active-payment
guard, insert the order in `PAYING`, reserve against `t_store_inventory`, insert
`t_inventory_reservation` rows, insert `RESERVE` inventory commands, and commit. No central
inventory call is made on this path; the guard and reservation are local CAS operations.

All other triggers enter `PaymentPipeline`:

1. **Layer 0** (webhook triggers only): canonicalise, verify signature in constant time, check
   timestamp inside ±5 minutes, record the callback, reject with 401 before Redis/MySQL.
2. **Layer 1**: merchant order number idempotency `SET idempotency:{orderNo} 1 NX EX 300` for
   order creation (in this gateway profile the request id is the merchant order number);
   refund-only cooldown
   `SET cooldown:refund:{orderId}:{itemId}:{qty} 1 NX EX 10` unless `force=true`.
3. **Layer 2**: acquire `lock:order:{orderId}` or `lock:order_item:{itemId}` with owner UUID,
   bounded spin, and Lua owner-checked release. Item-level is only used for partial refunds and
   only when the order is `PAID`, `PARTIAL_REFUNDED`, or `REFUNDING`.
4. **Layer 3**: one short local transaction — load snapshots, run `FsmEngine`, apply actions, execute
   CAS, insert outbox rows and audit rows, register `afterCommit` dispatch. Release the lock in
   `finally` outside the transaction.
5. **Layer 4**: outbox channels run after commit or from schedulers.

Inventory commands are delivered after commit or by the inventory sweeper; they never run inside
the Redis lock or the payment transaction.

Lock ordering rule: never hold an order lock while acquiring an item lock. Item refunds take only
the item lock; the order status update to `REFUNDING` is an idempotent CAS that does not require
the order lock.

**Gateway I/O placement.** Events whose guards need a fresh observation (`MANUAL_CANCEL`, `EXPIRE`,
`STATUS_CHECK`) fetch it after Layer 1 and before Layer 2, with a configured timeout
(`gateway.query-timeout`, default 3 seconds). A timeout or connection error becomes `UNREACHABLE`.
The observation is passed in the context; no network call ever runs inside the Redis lock or the
Layer 3 transaction, preserving the sub-20ms lock hold. On a CAS conflict the service re-reads once
and re-evaluates; it re-fetches only when the new state still requires an observation. A stale
`UNPAID` observation that wrongly expires an order is financially safe: a later `PAY_SUCCESS`
arrives as rule 10 auto-reversal, which is why the observation may live outside the lock.
`FORCE_CLOSE` deliberately bypasses the gateway (rule 7).

**Audit durability.** Audit rows for rejected transitions and guard failures are written in a
`REQUIRES_NEW` transaction so they survive the business exception that rolls back the main work.

### 5.5 Redis layer

- `RedisKeys` centralises `idempotency:`, `cooldown:refund:`, `lock:order:`, `lock:order_item:`.
- `DistributedLock` uses `SET key owner NX PX ttl` with a short bounded spin and a Lua release
  script `if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else
  return 0 end`.
- `IdempotencyFilter` uses the merchant order number as the idempotency key (`SET
  idempotency:{orderNo} 1 NX EX 300`) for order creation. A duplicate returns HTTP 200 with the
  current order snapshot and `duplicate = true`; it does not replay a stored response. A retry is
  a new order with a new order number, so it gets a new key. Refund initiation uses the unique
  refund request id plus the cooldown filter instead.
- `RefundCooldownFilter` is scoped to refund initiation only and is bypassable with `force=true`.
- `OrderReadCache` writes `cache:order:{orderNo}` after a committed transition (the spec's
  "refresh Redis read-cache" action) with a 5-minute TTL and is invalidated on every state change.
  `GET /api/orders/{orderNo}` reads through it and falls back to MySQL, which remains the source
  of truth.
- Lua scripts are `DefaultRedisScript` beans loaded once; no Redisson.

### 5.6 Webhook security

- `WebhookCanonicalizer` builds `timestamp + "\n" + nonce + "\n" + rawBody` (UTF-8), matching the
  API contract. Vendor-specific adapters may canonicalize their own parameter form before calling
  the verifier.
- `HmacSha256Verifier` and `Rsa2Verifier` implement a common `SignatureVerifier`; comparison uses
  `MessageDigest.isEqual`.
- `ReplayGuard` parses the epoch-second `timestamp` and rejects deviations over 300 seconds.
  Nonces are stored for 600 seconds (twice the window), so a future-dated timestamp cannot outlive
  its nonce.
- Algorithm and keys come from configuration; secrets are environment variables, never committed.
- A valid callback is persisted in `t_webhook_callback` before dispatch so duplicates and unknown
  refund IDs remain replayable.
- **Channel transaction correlation.** A payment callback or status observation is correlated by
  `(merchant, orderNo, channelTxId)`. The order stores the channel transaction id returned
  synchronously at submission; one local order maps to exactly one gateway transaction. The order
  number and channel transaction id are one-to-one, so a matching pair is expected. A mismatched
  pair is an invariant violation, not a business scenario: store the callback, raise a P1 alert,
  and reject it without changing state or refunding; it is never processed against this order.
  Re-collection is a new local order with a new order number and a new gateway transaction,
  grouped by `basket_id`; the status check compares the returned id with the stored order id and
  never records a different id silently.

### 5.7 Outbox and schedulers

- Task types: `REFUND`, `STATUS_CHECK`, `CLOSE_ORDER`. Statuses: `PENDING`, `SENT`,
  `DEAD_LETTER`.
- `CLOSE_ORDER` is a system-initiated asynchronous cleanup task with no human actor, enqueued in
  the same transaction on `PAY_FAILED`, `CLOSED`, `EXPIRED`, and `FORCE_CLOSED`. It calls the
  gateway close API, maps the vendor response to a domain result, and performs a status query when
  the response is ambiguous. A confirmed close sets `gateway_closed = true`; an `ALREADY_PAID`
  result feeds `PAY_SUCCESS` instead. On exhaustion it marks `DEAD_LETTER`, sets
  `need_reconcile = true`, enqueues `STATUS_CHECK`, and raises a P1 alert.
- **Close-order actors.** Always name the actor: (1) cashier manual close, triggered by
  `MANUAL_CANCEL` and executed synchronously after a confirmed-unpaid query; (2) manager force
  close, triggered by `FORCE_CLOSE` with a manager token and executed asynchronously; (3) system
  cleanup close, the `CLOSE_ORDER` task above; (4) reconciliation close, run by the reconciler
  when it finds a gateway transaction still open. The phrase "close the order" without an actor is
  ambiguous and must not appear in code, tests, logs, or API descriptions.
- Inventory commands use a separate `t_inventory_command` table with `RESERVE`, `CONSUME`, and
  `RELEASE`, the same exponential-backoff schedule, and idempotency key `(orderId, itemId,
  action)`. They are not gateway tasks and do not change the `REFUND` / `STATUS_CHECK` contract.
- `MAX_RETRY_COUNT = 6`, base delay 10s, `next_retry_at = now + min(10s * 2^retry_count, maxBackoff)`.
- `AfterCommitDispatcher` sends the first attempt asynchronously and marks only success as `SENT`.
- `OutboxSweeper` processes `PENDING` rows with `next_retry_at <= now()`.
- `StalePaymentScanner` raises `EXPIRE` for `PAYING` past `payment_timeout`. In this gateway
  profile `PAY_FAILED` is final and is closed immediately; there is no same-order retry window.
- `InventoryCommandProcessor` delivers `RESERVE` / `CONSUME` / `RELEASE` commands with backoff and
  `DEAD_LETTER` on exhaustion; `InventoryReconciler` compares local pools and reservations with
  central inventory and online holds, raising P1/ops tasks for mismatches and shortfalls.
- On exhaustion, `OutboxProcessor` marks `DEAD_LETTER` and raises `REFUND_FAILED_EXHAUSTED` for
  `REFUND`, or keeps/handles status per rule 16f for `STATUS_CHECK`.
- Schedulers are disabled in pure unit tests and enabled in integration tests with a controllable
  `Clock`; no test waits on wall-clock minutes.
- Gateway calls use the unique `refund_id` as the idempotency key.
- Synchronous `refund()` results determine delivery, not settlement. The gateway contract is that
  `refund()` returns only `ACCEPTED` (request accepted, settlement is asynchronous),
  `RETRYABLE_FAILURE`, or `NON_RETRYABLE_REJECTION`; it never returns a settlement. `ACCEPTED`
  marks the outbox row `SENT`, and settlement waits for a signed `REFUND_CALLBACK_SUCCESS`. A
  retryable failure leaves the row `PENDING` with an incremented retry count and backoff. A
  non-retryable rejection marks the row `DEAD_LETTER` and runs `REFUND_REJECTED` through the
  pipeline, so it never consumes the six retries (rule 14b).
- A `REFUND_CALLBACK_FAILED` webhook is classified by its channel failure code. A retryable code
  reopens a `SENT` row to `PENDING` and recomputes `next_retry_at` (rule 14a). A non-retryable
  code (refund window elapsed, original transaction not found, insufficient merchant balance,
  policy rejection) skips retries entirely and raises `REFUND_REJECTED` (rule 14b).
- A `REFUND_CALLBACK_SUCCESS` for an unknown `refund_id` or a mismatched amount changes no order
  state: the callback is stored in `t_webhook_callback` for replay and a P1 alert is raised.
- `STATUS_CHECK` outcome mapping depends on the current state: for `PAYING`, `PAID` raises
  `STATUS_CHECK` (rules 16a/16b) and `UNPAID` / `CLOSED` raises `STATUS_CHECK` (16c). For
  `FORCE_CLOSED` / `EXPIRED`, `PAID` raises `STATUS_CHECK` (16d → `ABNORMAL_REFUNDING`);
  `CLOSED` (confirmed closed and unpaid) raises `RECONCILE_CONFIRMED_UNPAID` (16e, clear
  `need_reconcile`); `UNPAID` (still open) keeps `need_reconcile` and retries the close. This is
  the only producer of `RECONCILE_CONFIRMED_UNPAID`.

### 5.8 Gateway abstraction

```java
public interface PaymentGatewayClient {
    GatewayPaymentObservation queryPayment(String orderNo);
    GatewayCloseResult closeOrder(String orderNo);
    GatewayRefundResult refund(RefundCommand command); // refundId is the idempotency key
    GatewayRefundObservation queryRefund(String refundId);
}
```

`closeOrder` returns a normalized `CLOSED`, `ALREADY_PAID`, `NEEDS_QUERY`, `RETRYABLE_FAILURE`, or
`NON_RETRYABLE_FAILURE`. When the vendor response says already paid without the paid amount, the
processor must call `queryPayment` before feeding `PAY_SUCCESS`; it must never synthesize the
amount from the order. JD Pay's general business codes map as follows: `0000` success;
`JMPT100005`, `JMPT100007`, `CASH000039` already expired or cancelled; `JMPT100006`,
`JMPT300023` already paid (query for the amount); `00001`, `JMPT100016`, `99999` need a status
query; channel/core/bank timeouts (`00007`, `00019`, `00052`, `99998`) query first, then retry;
signature, parameter, and merchant-configuration errors are non-retryable; system, network, and
frequency errors are retryable. The exact close-order codes must be checked against the vendor's
close-order document.

`refund()` reports acceptance only; settlement always arrives through the signed refund webhook.
The fake gateway is scripted to emit the corresponding callback in settlement scenarios and to
return terminal rejections in rejection scenarios.

`FakePaymentGateway` is scripted per order/refund in tests and supports `UNREACHABLE`, `PAID`,
`UNPAID`, `CLOSED`, `MATCH`, `MISMATCH`, `RETRYABLE_FAILURE`, and `NON_RETRYABLE_REJECTION`.
It is the default bean outside tests; real adapters are out of scope.

### 5.9 HTTP adapters

The full HTTP contract, error model, authentication model, attack controls, and end-to-end
verification scenarios are in [api.md](../../api.md) and [openapi.yaml](../../openapi.yaml). The
list below is the summary.

POS and operations:

- `POST /api/pos/orders` — create order, enter `PAYING`, return payment request data. Requires a
  merchant `orderNo`, a `storeId`, and a stable POS-generated `basketId` reused for every attempt
  on the same shopping basket. Reserves inventory in the local store pool before commit.
- `POST /api/pos/orders/{orderNo}/cancel` — cashier manual close, `MANUAL_CANCEL`; on a
  confirmed-unpaid result it also closes the gateway transaction.
- `POST /api/pos/orders/{orderNo}/force-close` — manager force close, `FORCE_CLOSE`, manager
  override token required.
- `POST /api/pos/orders/{orderNo}/items/{itemId}/refunds` — `APPLY_ITEM_REFUND`, `force` flag.
- `POST /api/pos/orders/{orderNo}/resolve-mismatch` — `RESOLVE_MISMATCH` with approval reference.
- `POST /api/pos/orders/{orderNo}/manual-refund-resolution` — `MANUAL_REFUND_RESOLVED`.
- `GET /api/orders/{orderNo}` — read model.

**No retry endpoint.** Re-collection is `POST /api/pos/orders/{orderNo}/cancel` (which closes the
old gateway transaction) followed by `POST /api/pos/orders` with the same `basketId`. The new
order is a normal order; the shared `basketId` is the only link. The old order remains terminal
and is never reopened; `basketId` belongs to the basket, not to the order. The FSM
`RETRY_PAYMENT` transition is not emitted by this gateway profile.

Webhooks:

- `POST /api/webhooks/pay` — `PAY_SUCCESS` / `PAY_FAILED`.
- `POST /api/webhooks/refund` — `REFUND_CALLBACK_SUCCESS` / `REFUND_CALLBACK_FAILED` /
  non-retryable rejection mapping.

Internal/scheduled:

- `POST /api/internal/orders/{orderNo}/status-check` — `STATUS_CHECK` for operations tooling.
- `POST /api/internal/webhooks/{callbackId}/replay` — replays a stored callback (including an
  unknown or mismatched refund callback) through the normal pipeline. The spec requires these
  callbacks to be stored for replay; this endpoint is the consumer.
- `GET /api/internal/inventory/shortfalls` — lists `ONLINE_ALLOCATION_SHORTFALL` events for
  operations and fulfilment tooling.

**Active-payment guard.** The server rejects `POST /api/pos/orders` with 409
`ACTIVE_PAYMENT_EXISTS` when an order with the same `basketId` is `PAYING` or `AMOUNT_MISMATCH`.
Enforcement is both a query check and a MySQL `STORED` generated column `active_basket_key` (the
basket id for those states, `NULL` otherwise) with a unique index, so two concurrent requests
cannot both pass. A `PAY_FAILED` order is final and does not block a new order; its system cleanup
close runs asynchronously. The 409 body carries the existing `orderNo` so the POS can resume or
cancel it. This is the real-time layer against cross-order double collection. A payment submission
for an order already in `PAYING` or `PAID` is rejected; re-scanning the same QR reuses the existing
gateway transaction.

**Inventory conflict policy.** Default `PHYSICAL_PRIORITY`: an in-store sale wins over an online
hold, with a recorded shortfall and an `ONLINE_ALLOCATION_SHORTFALL` event; the fulfilment system
handles the online order outside this repository. A shortfall caused by another POS hold or an
exhausted store allocation is rejected with `INSUFFICIENT_STORE_STOCK`. The policy is
configuration, not hard-coded.

**Duplicate-payment reconciliation.** A scheduled reconciler groups orders by `basket_id` and
raises a P1 alert when more than one order for the same basket reached `PAID`. Split payments are
out of scope: one basket expects exactly one successful payment, so more than one `PAID` order for
a basket is always an anomaly. This is the backstop for cases the guard cannot see, including
offline POS creation and force-closed orders. The runbook covers manual refund of the duplicate
charge and handles any remaining extreme case.

Error mapping: 401 invalid signature/replay; 409 optimistic conflict, transient lock contention, or
`ACTIVE_PAYMENT_EXISTS`; 422 rejected transition or guard failure; 503 gateway unreachable with
retryable error; 200 for idempotent absorption.

Manager override is validated against `security.manager-override-token` from configuration; full
authentication is out of scope.

### 5.10 Observability

- Audit rows for every decision, including no-ops and rejects.
- Structured INFO logs for accepted transitions, WARN for anomaly alerts, ERROR for P1 financial
  alerts.
- Micrometer counters for transitions, outbox outcomes, signature failures, lock contention,
  inventory reservations/consumes/releases by outcome, online-allocation shortfalls, inventory
  command deliveries, and active-payment guard rejections; Actuator health for MySQL and Redis.

## 6. Delivery slices

Each slice is independently reviewable and ends with a green test run.

1. **Domain + FSM.** Enums, snapshots, context, transition table, engine. Acceptance: parameterised
   matrix test with one case per row in `state-machine.md`, including rejected and no-op rows.
2. **Persistence.** Flyway schema (store pool, reservations, inventory commands, `basket_id`,
   active-basket generated column), entities, mappers, repositories, native CAS. Acceptance: CAS
   integration tests on real MySQL, including zero-row conflicts, item quantity/money guards,
   unique active-basket enforcement, and store-pool reservation with physical-priority shortfall.
3. **Redis defences.** Keys, lock, Lua release, idempotency, cooldown. Acceptance: real-Redis tests
   including owner-token safety and duplicate-key short-circuit.
4. **Payment pipeline.** Order-creation reservation, Layers 0–3 for forward flows: pay
   success/mismatch/failure, re-collection via cancel plus create, cancel, expiry, force close,
   amount-mismatch resolution, late payment, consume/release inventory actions, physical-priority
   shortfall, and read-cache refresh. Acceptance: service integration tests against MySQL + Redis for every
   forward/reverse rule, including cache consistency and shortfall handling.
5. **Refunds.** Item refund initiation, settlement closure, retry/failure/rejection/exhaustion,
   manual resolution, and the synchronous-result-to-outbox mapping. Acceptance: rule 12–15
   integration tests plus concurrent multi-item refund race test with no deadlock and no
   over-refund.
6. **Outbox + schedulers.** Gateway outbox channels, stale scanner, dead-letter branching, plus
   the inventory command processor and reconciler. Acceptance: fake-gateway and fake-inventory
   tests for happy path, transient failure, exhaustion, shortfall propagation, and
   `STATUS_CHECK` reconciliation outcomes, using an injected clock.
7. **Web adapters + end-to-end.** Controllers, DTOs, exception mapping, signature verification,
   replay window, stored-callback replay endpoint, active-payment guard, duplicate-payment
   reconciler. Acceptance: MockMvc signature tests and Testcontainers scenarios covering normal
   payment, late payment auto-refund, partial refund, force-close reconciliation, replay of an
   unknown refund callback, and cross-order double collection stopped by the guard, plus an
   online-hold shortfall resolved by physical priority.
8. **Docs and hardening.** README status, run instructions, architecture notes, final
   `./mvnw verify`, and a review of every spec rule against its test.

## 7. Test strategy

- **Unit:** FSM table (every matrix row), guards, canonicalizer, backoff calculation, signature
  helpers with known vectors.
- **Integration:** repositories and CAS on MySQL, Redis scripts and locks on Redis, pipeline
  services on both.
- **Concurrency:** `ExecutorService` + `CountDownLatch` for duplicate `PAY_SUCCESS`, concurrent
  refunds on different items, concurrent refund on the same item, and lock release after owner
  mismatch.
- **End-to-end:** HTTP-level scenarios with webhook signatures and the fake gateway.
- Test names carry the rule id (for example `rule13b_settlesToFullRefund`) so coverage is auditable.

## 8. Decisions taken by the builder

These decisions are normative and numbered in [invariants.md](../../invariants.md). Where a decision
below deviates from the upstream rules in `docs/spec.md`, the invariant wins.

- Flyway for schema; Hibernate never creates tables.
- Single Maven module; package-by-feature under `com.resilientpay.payment`.
- Pure FSM and immutable domain snapshots; entities and mappers at the persistence edge.
- Native SQL CAS rather than JPA version-only optimistic locking, because item deduction needs
  quantity and amount predicates.
- Audit, webhook replay, store inventory, reservation, and inventory command tables in addition
  to the four tables named in the spec.
- `Clock` injection everywhere; schedulers are off by default in unit tests.
- Fake gateway as the default adapter; real provider integration explicitly out of scope.
- Manager override uses a configured token; full IAM out of scope.
- Actuator + Micrometer for a production reference, without adding a metrics backend.
- Gateway observations are fetched before lock acquisition; `FORCE_CLOSE` bypasses the gateway.
  No network call runs inside the lock or the Layer 3 transaction.
- Refund settlement is webhook-driven; synchronous `refund()` results only drive outbox delivery,
  retry, and non-retryable rejection.
- `CLOSE_ORDER` is an independent outbox task type, enqueued on `PAY_FAILED`, `CLOSED`, `EXPIRED`,
  and `FORCE_CLOSED`; it owns the close → optional status query → retry/dead-letter workflow.
- `PAY_FAILED` has no retry window in this gateway profile; the close task runs immediately.
- A definitive payment failure stays `PAY_FAILED` and is never converted to `EXPIRED`. It releases
  the reservation and unblocks a new order immediately; the system cleanup close runs
  asynchronously and only records `gateway_closed`. `EXPIRED` remains for timeout, lost callback,
  or an unknown gateway result.
- Inventory uses a per-store allocation with a local reservation at order creation. The
  reservation is synchronous and atomic against the local store pool but never calls the central
  inventory service on the POS hot path; propagation is asynchronous through
  `t_inventory_command`.
- The default inventory conflict policy is `PHYSICAL_PRIORITY`: an in-store sale wins over an
  online hold and emits `ONLINE_ALLOCATION_SHORTFALL`. Online-order re-sourcing, substitution, and
  refunds are explicitly out of scope for this repository.
- Reservations follow the order lifecycle: consume on `PAID`, release on
  `CLOSED`/`EXPIRED`/`FORCE_CLOSED`, freeze on `AMOUNT_MISMATCH`, and release before a late-payment
  refund.
- Cross-order double collection is defended in three layers: a server-side active-payment guard on
  `basketId`, a T+1 duplicate-payment reconciler, and a runbook for the remaining extreme cases.
- The merchant order number and channel transaction id are one-to-one. A mismatched pair is an
  invariant violation, not a business scenario: store the callback, raise a P1 alert, and reject
  it without changing state or refunding. Rule 3b's same-order different-TxID case does not occur
  under this gateway profile.
- Abnormal refunds are order-level: no item allocation, null `item_id`, no refunded quantity.
- The Redis read cache is implemented for `GET /api/orders/{orderNo}` as the spec's read-cache
  refresh action requires.
- `merchant_id` is a first-class order column and part of the `PAY_SUCCESS` identity guard.
- A duplicate merchant order number on create returns the current order snapshot with
  `duplicate = true`; the merchant order number is also the gateway idempotency key.
- Unknown or mismatched callbacks are persisted and replayable through an internal endpoint.
- The gateway returns the channel transaction id synchronously at payment submission; one local
  order maps to exactly one gateway transaction. Callbacks and status checks correlate against
  `t_order.channel_tx_id`; retries create new orders, not new attempts on the same order.
- There is no same-order retry. Re-collection closes the old order and creates a new normal order
  with the same `basket_id`; the new order is indistinguishable from any other order except for
  the shared basket. The spec's `PAY_FAILED + RETRY_PAYMENT → PAYING` row is retained only for
  spec parity and unit tests and is never emitted by this gateway profile.
- `CLOSED`, `EXPIRED`, and `FORCE_CLOSED` are never reused. `basketId` identifies the shopping
  basket across orders; a new order for the same basket has a new `order_no` and the same
  `basket_id`. Split payments are out of scope, so more than one `PAID` order per basket is an
  anomaly.
- Audit rows for rejected transitions use `REQUIRES_NEW` so they survive the business exception.

## 9. Left to the builder

- Exact index and column types, constraint names, and migration file granularity.
- Class and method naming inside the agreed packages.
- Fixture builders and test data conventions.
- Precise JSON payload shapes for outbox tasks and webhook DTOs, kept stable and documented.
- Whether guards and actions live in one file per state group or one file per rule; the matrix and
  public behaviour are fixed, the file split is not.
