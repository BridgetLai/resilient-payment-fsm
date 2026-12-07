# Order State Machine

This document is the visual companion to [spec.md](spec.md) sections 3 and 4. The specification is the source of truth; if a transition changes there, update the diagram and tables below in the same commit.

## Terms and invariants

| Term | Definition |
| --- | --- |
| `paidAmount` | The amount actually received in the verified `PAY_SUCCESS` callback, including its currency. |
| `amountMatch` | `paidAmount == orderAmount` **and** currency, merchant, and order identifiers all match. |
| `refundableAmount` | Per-item share of `paidAmount` allocated pro-rata after order-level discounts, so that `sum(refundableAmount) == paidAmount`. |
| In-flight refund | A `t_refund_order` that is not yet `REFUND_SUCCESS`, `REFUND_REJECTED`, or `WRITTEN_OFF`. |
| `totalSettledRefundAmount` | Sum of all refunds on the order marked `REFUND_SUCCESS`. |
| `FULL_REFUNDED` invariant | No in-flight refund, `totalSettledRefundAmount == paidAmount`, and every item has `refundable_qty == 0`. |

## State diagram

```mermaid
stateDiagram-v2
    direction LR

    [*] --> PAYING

    PAYING --> PAID: PAY_SUCCESS · amount and currency match
    PAYING --> AMOUNT_MISMATCH: PAY_SUCCESS · amount or currency mismatch
    PAYING --> PAY_FAILED: PAY_FAILED
    PAYING --> CLOSED: MANUAL_CANCEL · gateway confirms unpaid
    PAYING --> PAID: MANUAL_CANCEL · gateway paid, match
    PAYING --> AMOUNT_MISMATCH: MANUAL_CANCEL · gateway paid, mismatch
    PAYING --> EXPIRED: EXPIRE · gateway confirms unpaid
    PAYING --> EXPIRED: EXPIRE · gateway unreachable, need_reconcile
    PAYING --> PAID: EXPIRE · gateway reports paid, match
    PAYING --> AMOUNT_MISMATCH: EXPIRE · gateway reports paid, mismatch
    PAYING --> FORCE_CLOSED: FORCE_CLOSE · manager token
    PAYING --> PAID: STATUS_CHECK · paid, match
    PAYING --> AMOUNT_MISMATCH: STATUS_CHECK · paid, mismatch
    PAYING --> EXPIRED: STATUS_CHECK · unpaid

    PAY_FAILED --> PAYING: RETRY_PAYMENT · inside retry window
    PAY_FAILED --> EXPIRED: EXPIRE · retry window elapsed
    PAY_FAILED --> CLOSED: MANUAL_CANCEL · gateway confirms unpaid
    PAY_FAILED --> PAID: MANUAL_CANCEL · gateway paid, match
    PAY_FAILED --> AMOUNT_MISMATCH: MANUAL_CANCEL · gateway paid, mismatch

    AMOUNT_MISMATCH --> ABNORMAL_REFUNDING: RESOLVE_MISMATCH · approval recorded

    CLOSED --> ABNORMAL_REFUNDING: PAY_SUCCESS · late payment
    EXPIRED --> ABNORMAL_REFUNDING: PAY_SUCCESS · late payment
    PAY_FAILED --> ABNORMAL_REFUNDING: PAY_SUCCESS · late payment
    FORCE_CLOSED --> ABNORMAL_REFUNDING: PAY_SUCCESS · reconcile found paid

    FORCE_CLOSED --> FORCE_CLOSED: RECONCILE_CONFIRMED_UNPAID · clear flag
    EXPIRED --> EXPIRED: RECONCILE_CONFIRMED_UNPAID · clear flag

    PAID --> REFUNDING: APPLY_ITEM_REFUND
    PARTIAL_REFUNDED --> REFUNDING: APPLY_ITEM_REFUND
    REFUNDING --> REFUNDING: APPLY_ITEM_REFUND · another item

    REFUNDING --> REFUNDING: REFUND_CALLBACK_SUCCESS · other refunds in flight
    REFUNDING --> FULL_REFUNDED: REFUND_CALLBACK_SUCCESS · all settled, fully refunded
    REFUNDING --> PARTIAL_REFUNDED: REFUND_CALLBACK_SUCCESS · all settled, amount remains
    REFUNDING --> REFUND_MANUAL_REQUIRED: REFUND_CALLBACK_SUCCESS · invariant violation
    REFUNDING --> REFUNDING: REFUND_CALLBACK_FAILED · retry with backoff
    REFUNDING --> REFUND_MANUAL_REQUIRED: REFUND_REJECTED · non-retryable
    REFUNDING --> REFUND_MANUAL_REQUIRED: REFUND_FAILED_EXHAUSTED

    ABNORMAL_REFUNDING --> FULL_REFUNDED: REFUND_CALLBACK_SUCCESS · amount matches paid
    ABNORMAL_REFUNDING --> ABNORMAL_REFUNDING: REFUND_CALLBACK_FAILED · retry with backoff
    ABNORMAL_REFUNDING --> REFUND_MANUAL_REQUIRED: REFUND_REJECTED · non-retryable
    ABNORMAL_REFUNDING --> REFUND_MANUAL_REQUIRED: REFUND_FAILED_EXHAUSTED

    REFUND_MANUAL_REQUIRED --> REFUND_MANUAL_REQUIRED: REFUND_CALLBACK_SUCCESS · record, notify ops
    REFUND_MANUAL_REQUIRED --> FULL_REFUNDED: MANUAL_REFUND_RESOLVED · fully refunded
    REFUND_MANUAL_REQUIRED --> PARTIAL_REFUNDED: MANUAL_REFUND_RESOLVED · amount remains
    REFUND_MANUAL_REQUIRED --> REFUND_MANUAL_REQUIRED: MANUAL_REFUND_RESOLVED · written off

    PAID --> PAID: PAY_SUCCESS · duplicate
    AMOUNT_MISMATCH --> AMOUNT_MISMATCH: PAY_SUCCESS · duplicate
    REFUNDING --> REFUNDING: PAY_SUCCESS · duplicate
    PARTIAL_REFUNDED --> PARTIAL_REFUNDED: PAY_SUCCESS · duplicate
    FULL_REFUNDED --> FULL_REFUNDED: PAY_SUCCESS · duplicate
    ABNORMAL_REFUNDING --> ABNORMAL_REFUNDING: PAY_SUCCESS · duplicate
    PAY_FAILED --> PAY_FAILED: PAY_FAILED · duplicate
    CLOSED --> CLOSED: PAY_FAILED · duplicate
    EXPIRED --> EXPIRED: PAY_FAILED · duplicate
    FORCE_CLOSED --> FORCE_CLOSED: PAY_FAILED · duplicate

    FULL_REFUNDED --> [*]
```

> GitHub renders the diagram above natively. In other viewers, use a Markdown preview with Mermaid support (for example the "Markdown Preview Mermaid Support" extension for VS Code).

`CLOSED`, `EXPIRED`, `PAY_FAILED`, and `FORCE_CLOSED` are terminal **for payment** but may still absorb a late `PAY_SUCCESS` (rule 10). `REFUND_MANUAL_REQUIRED` may additionally absorb a manual resolution (rule 15). None of them is drawn to `[*]` for that reason.

## State inventory

| State | Kind | Meaning |
| --- | --- | --- |
| `PAYING` | Initial | Payment requested at the POS, waiting for the gateway result and subject to `payment_timeout`. |
| `PAID` | Settled | Payment confirmed; `paidAmount` matched the order amount and was allocated across items. |
| `AMOUNT_MISMATCH` | Frozen, pending resolution | Callback amount or currency differs from the order; inventory frozen and a critical alert raised. Exits only through `RESOLVE_MISMATCH`. |
| `PAY_FAILED` | Awaiting retry or expiry | Gateway reported failure; the customer may retry on the same order inside the retry window. |
| `CLOSED` | Terminal for payment | Operator cancelled the order after the gateway confirmed it is unpaid. |
| `EXPIRED` | Terminal for payment | System closed the order on timeout (lost callback, abandoned QR, dead terminal). Carries `need_reconcile` when the gateway could not be reached. |
| `FORCE_CLOSED` | Terminal with reconciliation flag | Break-glass close during an outage; inventory released locally, `need_reconcile = true`, deferred `STATUS_CHECK` queued. |
| `ABNORMAL_REFUNDING` | Transient | A late payment or resolved mismatch requires a full refund of the actual paid amount; the refund is in flight. |
| `REFUNDING` | Transient | At least one item refund is in flight; no refund has settled yet, or others are still pending. |
| `PARTIAL_REFUNDED` | Refundable, stable | No refund is in flight, at least one refund has settled, and `totalSettledRefundAmount < paidAmount`. |
| `FULL_REFUNDED` | Terminal | No refund is in flight and `totalSettledRefundAmount == paidAmount`; every item is fully refunded. |
| `REFUND_MANUAL_REQUIRED` | Terminal, manual | Retries exhausted, a non-retryable rejection occurred, or a refund invariant broke. P1 alert raised; released by `MANUAL_REFUND_RESOLVED` or a formally approved write-off. |

## Transition matrix

Guards are evaluated before the transition and CAS update. Every accepted transition below is a row in the FSM table. Rule numbers match [spec.md section 4](spec.md#4-exhaustive-state-transition-matrix-requirements-16-complete-rules).

| # | From | Event | Guard | To |
| --- | --- | --- | --- | --- |
| 1 | `PAYING` | `PAY_SUCCESS` | `amountMatch == true` | `PAID` |
| 2 | `PAYING` | `PAY_SUCCESS` | `amountMatch == false` | `AMOUNT_MISMATCH` |
| 3a | `PAID`, `AMOUNT_MISMATCH`, `ABNORMAL_REFUNDING`, `REFUNDING`, `PARTIAL_REFUNDED`, `FULL_REFUNDED`, `REFUND_MANUAL_REQUIRED` | `PAY_SUCCESS` | duplicate of an already recorded success | same state (idempotent no-op) |
| 3b | `PAID` | `PAY_SUCCESS` | different channel TxID (duplicate payment) | `PAID` + P1 alert + manual refund of the duplicate charge |
| 4a | `PAYING` | `PAY_FAILED` | none | `PAY_FAILED` |
| 4b | `PAY_FAILED` | `RETRY_PAYMENT` | inside retry window and attempts < max | `PAYING` |
| 4c | `PAY_FAILED` | `EXPIRE` | retry window elapsed | `EXPIRED` (+ `need_reconcile` and `STATUS_CHECK` if the gateway is unreachable) |
| 5a | `PAYING`, `PAY_FAILED` | `MANUAL_CANCEL` | gateway confirms unpaid | `CLOSED` |
| 5b | `PAYING`, `PAY_FAILED` | `MANUAL_CANCEL` | gateway reports paid, `amountMatch == true` | `PAID` |
| 5c | `PAYING`, `PAY_FAILED` | `MANUAL_CANCEL` | gateway reports paid, `amountMatch == false` | `AMOUNT_MISMATCH` |
| 5d | `PAYING`, `PAY_FAILED` | `MANUAL_CANCEL` | gateway unreachable or timeout | same state (no change, retryable error) |
| 6a | `PAYING` | `EXPIRE` | timeout elapsed, gateway confirms unpaid | `EXPIRED` |
| 6b | `PAYING` | `EXPIRE` | timeout elapsed, gateway unreachable | `EXPIRED` + `need_reconcile` + `STATUS_CHECK` |
| 6c | `PAYING` | `EXPIRE` | gateway reports paid, `amountMatch == true` | `PAID` |
| 6d | `PAYING` | `EXPIRE` | gateway reports paid, `amountMatch == false` | `AMOUNT_MISMATCH` |
| 7 | `PAYING` | `FORCE_CLOSE` | manager override token | `FORCE_CLOSED` |
| 8a | `PAID`, `REFUNDING`, `PARTIAL_REFUNDED`, `FULL_REFUNDED`, `AMOUNT_MISMATCH` | `FORCE_CLOSE` | none | reject with business exception |
| 8b | `PAID`, `REFUNDING`, `PARTIAL_REFUNDED`, `FULL_REFUNDED` | `PAY_FAILED` | none | same state + P1 anomaly alert |
| 9 | `PAY_FAILED`, `CLOSED`, `EXPIRED`, `FORCE_CLOSED`, `REFUND_MANUAL_REQUIRED` | `PAY_FAILED` | none | same state (idempotent no-op) |
| 10 | `CLOSED`, `EXPIRED`, `PAY_FAILED`, `FORCE_CLOSED` | `PAY_SUCCESS` | none | `ABNORMAL_REFUNDING` |
| 11 | `AMOUNT_MISMATCH` | `RESOLVE_MISMATCH` | risk/operations approval recorded | `ABNORMAL_REFUNDING` |
| 12 | `PAID`, `PARTIAL_REFUNDED`, `REFUNDING` | `APPLY_ITEM_REFUND` | `applyQty > 0`, `item.refundableQty >= applyQty`, `item.refundableAmount >= refundAmount` | `REFUNDING` |
| 13a | `REFUNDING` | `REFUND_CALLBACK_SUCCESS` | other refunds still in flight | `REFUNDING` |
| 13b | `REFUNDING` | `REFUND_CALLBACK_SUCCESS` | no in-flight, `totalSettledRefundAmount == paidAmount`, `refundable_qty == 0` | `FULL_REFUNDED` |
| 13c | `REFUNDING` | `REFUND_CALLBACK_SUCCESS` | no in-flight, `0 < totalSettledRefundAmount < paidAmount` | `PARTIAL_REFUNDED` |
| 13d | `REFUNDING` | `REFUND_CALLBACK_SUCCESS` | no in-flight, quantity and money invariants disagree | `REFUND_MANUAL_REQUIRED` + P1 |
| 13e | `ABNORMAL_REFUNDING` | `REFUND_CALLBACK_SUCCESS` | settled amount equals actual `paidAmount` | `FULL_REFUNDED` |
| 13f | `PAID`, `PARTIAL_REFUNDED`, `FULL_REFUNDED` | `REFUND_CALLBACK_SUCCESS` | duplicate for an already settled refund | same state (idempotent no-op) |
| 14a | `REFUNDING`, `ABNORMAL_REFUNDING` | `REFUND_CALLBACK_FAILED` | retryable | same state, outbox back to `PENDING` with backoff |
| 14b | `REFUNDING`, `ABNORMAL_REFUNDING` | `REFUND_REJECTED` | non-retryable | `REFUND_MANUAL_REQUIRED` |
| 14c | `REFUNDING`, `ABNORMAL_REFUNDING` | `REFUND_FAILED_EXHAUSTED` | `retry_count >= 6` | `REFUND_MANUAL_REQUIRED` |
| 15a | `REFUND_MANUAL_REQUIRED` | `REFUND_CALLBACK_SUCCESS` | none | `REFUND_MANUAL_REQUIRED` (record settlement, notify ops) |
| 15b | `REFUND_MANUAL_REQUIRED` | `MANUAL_REFUND_RESOLVED` | outcome `REFUND_COMPLETED`, every refund settled | `FULL_REFUNDED` when settled == `paidAmount`, else `PARTIAL_REFUNDED` |
| 15c | `REFUND_MANUAL_REQUIRED` | `MANUAL_REFUND_RESOLVED` | outcome is `WRITTEN_OFF` with finance approval | `REFUND_MANUAL_REQUIRED` (persist `write_off_amount`) |
| 16a | `PAYING` | `STATUS_CHECK` | paid, `amountMatch == true` | `PAID` |
| 16b | `PAYING` | `STATUS_CHECK` | paid, `amountMatch == false` | `AMOUNT_MISMATCH` |
| 16c | `PAYING` | `STATUS_CHECK` | unpaid or gateway-closed | `EXPIRED` |
| 16d | `FORCE_CLOSED`, `EXPIRED` | `STATUS_CHECK` | paid | `ABNORMAL_REFUNDING` |
| 16e | `FORCE_CLOSED`, `EXPIRED` | `RECONCILE_CONFIRMED_UNPAID` | gateway confirms unpaid | same state, `need_reconcile` cleared |
| 16f | `PAYING`, `FORCE_CLOSED`, `EXPIRED` | `STATUS_CHECK` exhausted | `retry_count >= 6` | `PAYING` -> `EXPIRED`; others keep state; all set `need_reconcile` + `DEAD_LETTER` + P1 |
| 17 | `PAID`, `PARTIAL_REFUNDED` | `RECONCILE_EXTERNAL_REFUND` | reconciliation worker confirmed gateway payment + refund; refund row recorded | `REFUND_MANUAL_REQUIRED` + `need_reconcile` + P1 |

## Rejected and no-op events

These are intentional. They must be covered by tests so that no code path turns them into silent state changes.

| From | Event | Behaviour | Rule |
| --- | --- | --- | --- |
| `AMOUNT_MISMATCH`, `PAID`, `REFUNDING`, `PARTIAL_REFUNDED`, `FULL_REFUNDED` | `FORCE_CLOSE` | Reject with a business exception; captured money must be resolved through refund or reconciliation. | 8 |
| `PAID`, `REFUNDING`, `PARTIAL_REFUNDED`, `FULL_REFUNDED` | `PAY_FAILED` | Keep current state and raise a high-priority anomaly alert. | 8 |
| `PAY_FAILED`, `CLOSED`, `EXPIRED`, `FORCE_CLOSED`, `REFUND_MANUAL_REQUIRED` | `PAY_FAILED` | Keep current state as an idempotent no-op; record an audit entry only. | 9 |
| `PAYING`, `PAY_FAILED` | `MANUAL_CANCEL` while the gateway is unreachable | No state change; return a retryable error so the operator retries or escalates to `FORCE_CLOSE`. | 5 |
| `PAYING`, `AMOUNT_MISMATCH`, `PAY_FAILED`, `CLOSED`, `EXPIRED`, `FORCE_CLOSED`, `ABNORMAL_REFUNDING`, `FULL_REFUNDED`, `REFUND_MANUAL_REQUIRED` | `APPLY_ITEM_REFUND` | Reject; item refunds require a settled payment with no abnormal refund in flight. | 12 |
| `REFUNDING`, `ABNORMAL_REFUNDING`, `REFUND_MANUAL_REQUIRED` | `REFUND_CALLBACK_SUCCESS` with an unknown `refund_id` or a mismatched amount | No state change; store the callback for replay and raise a P1 alert. | 13 |
| `PAYING`, `AMOUNT_MISMATCH`, `PAY_FAILED`, `CLOSED`, `EXPIRED`, `FORCE_CLOSED` | any refund event (`REFUND_CALLBACK_SUCCESS`, `REFUND_CALLBACK_FAILED`, `REFUND_REJECTED`, `REFUND_FAILED_EXHAUSTED`) | No state change; store the callback for replay, audit it, and raise a P1 alert. No refund should exist before an order has a settled payment. | 13 |
| `PAID`, `PARTIAL_REFUNDED`, `FULL_REFUNDED`, `REFUND_MANUAL_REQUIRED` | refund failure, rejection, or exhaustion | No state change; store the callback for replay, audit it, and raise a P1 alert. A failure cannot belong to an in-flight refund. | 13 |
| `FORCE_CLOSED`, `EXPIRED` | `STATUS_CHECK` exhausted | Keep current state with `need_reconcile = true`, mark the outbox record `DEAD_LETTER`, raise a P1 reconciliation alert. | 16 |

### Idempotent absorption

An event whose fact is already reflected in the current state must return `200 OK`, write an audit entry, and change nothing. This covers duplicate `PAY_SUCCESS` with the same channel TxID, duplicate `PAY_FAILED` after the failure is recorded, duplicate `REFUND_CALLBACK_SUCCESS` for an already settled refund, and any callback while in `REFUND_MANUAL_REQUIRED`. Only a genuinely contradictory event (for example `PAY_FAILED` after `PAID`, or a refund callback whose amount does not match the request) raises an alert. No duplicate callback may produce a 5xx, otherwise the gateway keeps retrying for hours.
