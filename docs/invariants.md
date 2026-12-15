# Business Invariants

Normative, numbered invariants for this repository. They are the test-facing contract: each one
names where it is enforced and which test proves it, or is marked `GAP`.

Where an invariant conflicts with [spec.md](spec.md), this file wins. The rationale for each
deviation is recorded in
[design.md](superpowers/specs/2026-12-02-resilient-payment-fsm-design.md) §8.

Test names carry the rule or invariant id so coverage stays auditable.

---

## INV-1 — Omnichannel inventory with physical priority

**Rule.** Online and offline sales share one inventory pool. The POS must not oversell stock
promised to online orders, but it must not stop trading when the central inventory service is
unavailable. An in-store sale wins over an online hold: record the shortfall quantity and emit
`ONLINE_ALLOCATION_SHORTFALL`. Re-sourcing, substitution, and refunding the online order are
outside this repository.

**Spec relation.** Inherits spec §3 and the inventory actions in rules 1–16; constrains them with
the offline-first policy.

**Enforced by.** `service/InventoryService`, `service/InventoryReconciler`,
`persistence/StoreInventoryRepository`.

**Tests.** `InventoryServiceTest` covers reservation, physical priority, and shortfall emission.
`InventoryReconciler` has no test — **GAP**.

## INV-2 — One local order, one gateway transaction

**Rule.** A local merchant order number maps one-to-one to a gateway transaction id. The same
order must never be submitted for payment twice. A submission while the order is `PAYING` is
rejected. Re-scanning the same QR reuses the same gateway transaction. The gateway returns the
channel transaction id synchronously at submission; retries create new orders, not new attempts on
the same order.

**Spec relation.** Clarifies spec §3 Layer 1 and rule 1; matches design §8.

**Enforced by.** `service/OrderService` (creation and submission), `service/PaymentService`
(webhook callback path).

**Tests.** `OrderServiceTest.inv2_*` cover creation, order-number idempotency, the gateway-outage
retry, and concurrent retries converging on one channel transaction id.
`WebhookControllerTest.validDuplicatePaymentCallbackReturns200AndChangesStateOnce` covers the
callback path.

## INV-3 — Callback matching is pair-exact

**Rule.** The merchant order number and channel transaction id are one-to-one, and a callback must
match both. The callback merchant is validated against the order's acquiring-channel merchant
(`channel_merchant_id`), not against the platform tenant. A mismatched pair is an invariant
violation, not a business scenario: persist the callback for replay, raise a P1 alert, and do not
process or refund it against the order.
Cross-order duplicate charges are detected by `basketId` reconciliation. Under this gateway
profile, a same-order `PAY_SUCCESS` carrying a different TxID does not occur.

**Spec relation.** Deviates from rule 3b: the duplicate-payment sub-case is replaced by pair
validation plus basket reconciliation.

**Enforced by.** `security/WebhookVerificationService`, `service/CallbackCorrelationService`,
`service/PaymentService`, `service/PaymentPipeline`, `service/DuplicatePaymentReconciler`.

**Tests.** `WebhookControllerTest.unknownOrderStillReturns200AndKeepsTheCallback` and
`SchedulerTest.duplicatePaymentReconcilerAlertsOncePerBasket` cover pair validation and basket
reconciliation. The post-close/refund invariant branch is covered by the same webhook path.

## INV-4 — No same-order retry

**Rule.** Re-collection after a failed attempt closes the old order first and creates a new normal
order with the same `basketId`. The old order remains terminal and is never reused. The spec's
`PAY_FAILED` + `RETRY_PAYMENT` → `PAYING` row is retained only for specification parity and unit
tests; this gateway profile never emits `RETRY_PAYMENT`.

**Spec relation.** Deviates from rule 4b.

**Enforced by.** `fsm/OrderTransitionTable` (row retained), `service/OrderService` (new order on
re-collection).

**Tests.** `rule4b_*` prove the row's decision logic only; no integration test asserts that
re-collection creates a new order — **GAP**.

## INV-5 — Definitive failure stays `PAY_FAILED`

**Rule.** A definitive payment failure stays `PAY_FAILED` and is never converted to `EXPIRED`. It
releases the basket guard and inventory immediately. The system cleanup close runs asynchronously
and only records `gateway_closed`. `EXPIRED` is reserved for timeout, lost callback, or an unknown
gateway result.

**Spec relation.** Deviates from rule 4a, which keeps inventory reserved for a same-order retry.

**Enforced by.** `fsm/OrderTransitionTable` (`FAILED_ACTIONS`), `service/InventoryService`.

**Tests.** `rule4a_failureStaysFailedAndReleasesInventory`; `OrderServiceTest.inv5_*` cover the
basket unblocking and the refusal to attach a new payment code to a terminal order.

## INV-6 — Terminal for payment is not immutable

**Rule.** `CLOSED`, `EXPIRED`, and `FORCE_CLOSED` never accept a new payment, but a late
`PAY_SUCCESS` or a reconciliation result can still move them to `ABNORMAL_REFUNDING`. `PAID` is
settled, not terminal: refunds can follow. `FULL_REFUNDED` is the end of the order lifecycle.

**Spec relation.** Inherits rules 10, 13e, and 16d.

**Enforced by.** `fsm/OrderTransitionTable`.

**Tests.** `rule10_*`, `rule13e_*`, `rule16d_*`.

## INV-7 — Basket identity spans orders; no split payments

**Rule.** `basketId` identifies the physical shopping basket, not an order. After a failed or
closed order, a new order for the same basket gets a new `orderNo` and reuses the same `basketId`;
the old order stays terminal, and `basketId` never revives it. The active-basket guard is scoped by
`merchant_id + store_id + basket_id`, so the same basket id under another tenant or store does not
collide. One basket expects exactly one successful payment: more than one `PAID` order for the same
tenant/store/basket is an anomaly, not a legitimate installment. A new order is rejected with
`ACTIVE_PAYMENT_EXISTS` while the same tenant/store/basket has an order in `PAYING` or
`AMOUNT_MISMATCH`.

**Spec relation.** Extends rule 3b and design §8. Split payments are out of scope.

**Enforced by.** `service/OrderService` (active-basket guard and the `uk_active_basket` generated
column), `service/DuplicatePaymentReconciler`.

**Tests.** `OrderServiceTest.inv7_*` cover the `PAYING` and `AMOUNT_MISMATCH` guard and the
`PAY_FAILED` carve-out. `SchedulerTest.duplicatePaymentReconciler*` cover the T+1 reconciler.

## INV-8 — Close-order actors are explicit

**Rule.** Always name the actor when saying "close the order": cashier manual close, manager force
close, system cleanup close, or reconciliation close. `CLOSE_ORDER` is the system-initiated
asynchronous cleanup used on `PAY_FAILED`, `CLOSED`, `EXPIRED`, and `FORCE_CLOSED`. A close
response of "already paid" feeds `PAY_SUCCESS` through the normal pipeline and triggers an
automatic refund of the actual paid amount; the processor must query the gateway for the real
amount before refunding.

**Spec relation.** Operationalises rules 4a, 5, 7, 10, and 16.

**Enforced by.** `outbox/CloseOrderProcessor`, outbox task `CLOSE_ORDER`.

**Tests.** `rule7_*` prove the force-close decision. `OutboxProcessorTest` covers the
configuration close, `ALREADY_PAID` confirmation, `NEEDS_QUERY`, and ambiguous-result branches.
`PosOrderControllerTest` covers the operator close APIs.

## INV-9 — Scope guardrail

**Rule.** Online-order fulfilment, re-sourcing, substitution, and refunds are out of scope. This
repository produces only shortfall events and reconciliation data.

**Spec relation.** Inherits spec §1 and design §2 non-goals.

**Enforced by.** Nothing runtime; it is a review boundary.

**Tests.** Not directly testable.
