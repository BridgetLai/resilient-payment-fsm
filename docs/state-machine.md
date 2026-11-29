# Order State Machine

This document is the visual companion to [spec.md](spec.md) sections 3 and 4. The specification is the source of truth; if a transition changes there, update the diagram and tables below in the same commit.

## State diagram

```mermaid
stateDiagram-v2
    direction LR

    [*] --> PAYING

    PAYING --> PAID: PAY_SUCCESS, amount matches
    PAYING --> AMOUNT_MISMATCH: PAY_SUCCESS, amount mismatch
    PAYING --> PAY_FAILED: PAY_FAILED
    PAYING --> CLOSED: MANUAL_CANCEL, gateway confirms unpaid
    PAYING --> PAID: MANUAL_CANCEL, gateway reports paid
    PAYING --> FORCE_CLOSED: FORCE_CLOSE, override token or max timeout

    PAID --> PAID: PAY_SUCCESS, duplicate ignored

    CLOSED --> ABNORMAL_REFUNDING: PAY_SUCCESS, late payment
    PAY_FAILED --> ABNORMAL_REFUNDING: PAY_SUCCESS, late payment
    FORCE_CLOSED --> ABNORMAL_REFUNDING: PAY_SUCCESS, reconciliation found paid

    PAID --> PARTIAL_REFUNDED: APPLY_ITEM_REFUND, quantity available
    PARTIAL_REFUNDED --> PARTIAL_REFUNDED: APPLY_ITEM_REFUND, quantity available

    ABNORMAL_REFUNDING --> FULL_REFUNDED: REFUND_CALLBACK_SUCCESS
    PAID --> FULL_REFUNDED: REFUND_CALLBACK_SUCCESS, nothing left to refund
    PAID --> PARTIAL_REFUNDED: REFUND_CALLBACK_SUCCESS, items left to refund
    PARTIAL_REFUNDED --> FULL_REFUNDED: REFUND_CALLBACK_SUCCESS, nothing left to refund
    PARTIAL_REFUNDED --> PARTIAL_REFUNDED: REFUND_CALLBACK_SUCCESS, items left to refund

    ABNORMAL_REFUNDING --> REFUND_MANUAL_REQUIRED: REFUND_FAILED_EXHAUSTED
    PARTIAL_REFUNDED --> REFUND_MANUAL_REQUIRED: REFUND_FAILED_EXHAUSTED

    AMOUNT_MISMATCH --> [*]
    CLOSED --> [*]
    PAY_FAILED --> [*]
    FULL_REFUNDED --> [*]
    REFUND_MANUAL_REQUIRED --> [*]
```

> GitHub renders the diagram above natively. In other viewers, use a Markdown preview with Mermaid support (for example the "Markdown Preview Mermaid Support" extension for VS Code).

## State inventory

| State | Kind | Meaning |
| --- | --- | --- |
| `PAYING` | Initial | Payment requested at the POS, waiting for the gateway result. |
| `PAID` | Settled | Payment confirmed and the callback amount matched the order amount. |
| `AMOUNT_MISMATCH` | Frozen terminal | Callback amount differs from the order amount; order frozen and a critical security alert is raised. |
| `PAY_FAILED` | Terminal for payment | Gateway reported failure; reason code recorded and reserved inventory released. |
| `CLOSED` | Terminal for payment | Operator cancelled the order while it was still unpaid. |
| `FORCE_CLOSED` | Terminal with reconciliation flag | Break-glass close during an outage; inventory released locally, `need_reconcile = true`, deferred `STATUS_CHECK` queued. |
| `ABNORMAL_REFUNDING` | Transient | Late payment arrived for a closed, failed, or force-closed order; a full refund is in flight. |
| `PARTIAL_REFUNDED` | Refundable, stable | At least one item refund has been initiated or settled and refundable quantity remains. |
| `FULL_REFUNDED` | Terminal | Every refundable unit has been refunded and settled. |
| `REFUND_MANUAL_REQUIRED` | Terminal, manual | Outbox retries exhausted; P1 alert raised and the order is frozen for manual T+1 handling. |

## Transition matrix

Guards are evaluated before the transition and CAS update. Every accepted transition below is a row in the FSM table.

| # | From | Event | Guard | To |
| --- | --- | --- | --- | --- |
| 1 | `PAYING` | `PAY_SUCCESS` | `amountMatch == true` | `PAID` |
| 2 | `PAYING` | `PAY_SUCCESS` | `amountMatch == false` | `AMOUNT_MISMATCH` |
| 3 | `PAID` | `PAY_SUCCESS` | none | `PAID` (idempotent no-op) |
| 4 | `PAYING` | `PAY_FAILED` | none | `PAY_FAILED` |
| 6 | `PAYING` | `MANUAL_CANCEL` | gateway confirms unpaid | `CLOSED` |
| 6 | `PAYING` | `MANUAL_CANCEL` | gateway reports paid | `PAID` |
| 7 | `PAYING` | `FORCE_CLOSE` | manager token or max timeout breached | `FORCE_CLOSED` |
| 9 | `CLOSED` | `PAY_SUCCESS` | none | `ABNORMAL_REFUNDING` |
| 9 | `PAY_FAILED` | `PAY_SUCCESS` | none | `ABNORMAL_REFUNDING` |
| 9 | `FORCE_CLOSED` | `PAY_SUCCESS` | none | `ABNORMAL_REFUNDING` |
| 10 | `PAID` | `APPLY_ITEM_REFUND` | `item.refundableQty >= applyQty` | `PARTIAL_REFUNDED` |
| 10 | `PARTIAL_REFUNDED` | `APPLY_ITEM_REFUND` | `item.refundableQty >= applyQty` | `PARTIAL_REFUNDED` |
| 11 | `ABNORMAL_REFUNDING` | `REFUND_CALLBACK_SUCCESS` | none | `FULL_REFUNDED` |
| 11 | `PAID` | `REFUND_CALLBACK_SUCCESS` | `totalRemainingRefundableQty == 0` | `FULL_REFUNDED` |
| 11 | `PAID` | `REFUND_CALLBACK_SUCCESS` | `totalRemainingRefundableQty > 0` | `PARTIAL_REFUNDED` |
| 11 | `PARTIAL_REFUNDED` | `REFUND_CALLBACK_SUCCESS` | `totalRemainingRefundableQty == 0` | `FULL_REFUNDED` |
| 11 | `PARTIAL_REFUNDED` | `REFUND_CALLBACK_SUCCESS` | `totalRemainingRefundableQty > 0` | `PARTIAL_REFUNDED` |
| 12 | `ABNORMAL_REFUNDING` | `REFUND_FAILED_EXHAUSTED` | `retry_count >= 6` | `REFUND_MANUAL_REQUIRED` |
| 12 | `PARTIAL_REFUNDED` | `REFUND_FAILED_EXHAUSTED` | `retry_count >= 6` | `REFUND_MANUAL_REQUIRED` |

## Rejected and no-op events

These are intentional. They must be covered by tests so that no code path turns them into silent state changes.

| From | Event | Behaviour | Rule |
| --- | --- | --- | --- |
| `PAID`, `PARTIAL_REFUNDED`, `FULL_REFUNDED` | `PAY_FAILED` | Keep current state, raise a high-priority anomaly alert. | 5 |
| `PAID`, `PARTIAL_REFUNDED`, `FULL_REFUNDED` | `FORCE_CLOSE` | Reject with a business exception; paid orders must be refunded formally. | 8 |
| `PAYING` | `APPLY_ITEM_REFUND` | Reject; item refunds require a settled payment. | 10 |
| `ABNORMAL_REFUNDING`, `PARTIAL_REFUNDED` | `REFUND_CALLBACK_FAILED` | Keep current state; record the failure code and hand the outbox record back to the backoff queue. | 11 |
| `FORCE_CLOSED` | `STATUS_CHECK` exhausted | Keep `FORCE_CLOSED` with `need_reconcile = true`; mark the outbox record `DEAD_LETTER` and raise a P1 reconciliation alert. | 3 (Layer 4) |
