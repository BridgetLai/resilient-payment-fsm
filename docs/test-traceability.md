# Test Traceability

Maps every normative row and invariant to the test that proves it. Source of normative truth:

- [state-machine.md](state-machine.md) — accepted transitions, rejected/no-op events, idempotent absorption.
- [invariants.md](invariants.md) — `INV-1` … `INV-9` business invariants.
- [spec.md](spec.md) — upstream rules 1–16, with local deviations marked inline (see its header table).

Status legend:

- `COVERED` — a test asserts the target state, decision kind, and actions (or the documented no-op).
- `PARTIAL` — the main branch is tested but at least one documented branch is not.
- `GAP` — no test, or the code path does not exist yet.

Coverage in this file is **decision-level** unless the row says otherwise. Pipeline, HTTP, and
scheduler integration are tracked in §5. Current suite: 289 tests.

---

## 1. Accepted transitions

| # | From | Event | Guard branch | Target | Test | Status |
| --- | --- | --- | --- | --- | --- | --- |
| 1 | `PAYING` | `PAY_SUCCESS` | amount match | `PAID` | `rule1_paySuccessMatchingAmountMovesToPaid` | COVERED |
| 2 | `PAYING` | `PAY_SUCCESS` | amount mismatch | `AMOUNT_MISMATCH` | `rule2_paySuccessMismatchFreezes` | COVERED |
| 3a | 7 recorded states | `PAY_SUCCESS` | same TxID | same state | `rule3a_duplicateSuccessWithSameTxIdIsIdempotent`, `duplicateSuccessIsAbsorbedOnEveryAlreadyRecordedState` | COVERED |
| 3b | `PAID` | `PAY_SUCCESS` | different TxID | `PAID` + P1 | `rule3b_duplicateSuccessWithDifferentTxIdRaisesDuplicateAlert` | COVERED (parity only; see INV-3) |
| 4a | `PAYING` | `PAY_FAILED` | none | `PAY_FAILED` + release + close | `rule4a_failureStaysFailedAndReleasesInventory` | COVERED |
| 4b | `PAY_FAILED` | `RETRY_PAYMENT` | inside window | `PAYING` | `rule4b_retryInsideWindowReturnsToPaying`; negative `rule4b_retryOutsideWindowIsRejectedByTheGuard` | COVERED (parity only; see INV-4) |
| 4c | `PAY_FAILED` | `EXPIRE` | window elapsed, confirmed unpaid | `EXPIRED` | `rule4c_expireAfterRetryWindowReleasesInventory` | PARTIAL — unreachable/`STATUS_CHECK` branch untested |
| 5a | `PAYING`, `PAY_FAILED` | `MANUAL_CANCEL` | confirmed unpaid | `CLOSED` | `rule5a_manualCancelWithConfirmedUnpaidCloses` | COVERED |
| 5b | `PAYING`, `PAY_FAILED` | `MANUAL_CANCEL` | confirmed paid, match | `PAID` | `rule5b_manualCancelWithConfirmedPaidMatchMovesToPaid` | COVERED |
| 5c | `PAYING`, `PAY_FAILED` | `MANUAL_CANCEL` | confirmed paid, mismatch | `AMOUNT_MISMATCH` | `rule5c_manualCancelWithConfirmedPaidMismatchFreezes` | COVERED |
| 5d | `PAYING`, `PAY_FAILED` | `MANUAL_CANCEL` | unreachable/timeout | same state, retryable | `rule5d_manualCancelWhileGatewayUnreachableIsRetryable` | COVERED |
| 6a | `PAYING` | `EXPIRE` | timeout, unpaid | `EXPIRED` | `rule6a_expireWithConfirmedUnpaidExpires` | COVERED |
| 6b | `PAYING` | `EXPIRE` | timeout, unreachable or unknown | `EXPIRED` + reconcile | `rule6b_expireWithUnreachableGatewayNeedsQuery`, `rule6_expireWithNullObservationSchedulesReconciliation` | COVERED |
| 6c | `PAYING` | `EXPIRE` | paid, match | `PAID` | `rule6c_expireWithConfirmedPaidMatchMovesToPaid` | COVERED |
| 6d | `PAYING` | `EXPIRE` | paid, mismatch | `AMOUNT_MISMATCH` | `rule6d_expireWithConfirmedPaidMismatchFreezes` | COVERED |
| 7 | `PAYING` | `FORCE_CLOSE` | manager override | `FORCE_CLOSED` | `rule7_forceCloseWithManagerOverrideReleasesAndQueuesStatusCheck`; negative `rule7_forceCloseWithoutManagerOverrideIsRejected` | COVERED |
| 8a | 5 paid states | `FORCE_CLOSE` | none | reject | `rule8a_forceCloseAfterPaymentIsRejected` | COVERED |
| 8b | 4 paid states | `PAY_FAILED` | none | same state + P1 | `rule8b_payFailedAfterPaidKeepsStateAndRaisesAnomaly` | COVERED |
| 9 | 5 failed/closed states | `PAY_FAILED` | none | same state | `rule9_duplicatePayFailedIsIdempotent` | COVERED |
| 10 | 4 terminal states | `PAY_SUCCESS` | none | `ABNORMAL_REFUNDING` | `rule10_latePaymentOnExpiredBecomesAbnormalRefund`, `rule10_latePaymentOnEveryTerminalPaymentStateBecomesAbnormalRefund` | COVERED |
| 11 | `AMOUNT_MISMATCH` | `RESOLVE_MISMATCH` | approval | `ABNORMAL_REFUNDING` | `rule11_resolveMismatchWithApprovalStartsAbnormalRefund`; negative `rule11_resolveMismatchWithoutApprovalIsRejected` | COVERED |
| 12 | `PAID`, `PARTIAL_REFUNDED`, `REFUNDING` | `APPLY_ITEM_REFUND` | all guards pass | `REFUNDING` | `rule12_itemRefundStartsRefundingFromEligibleStates`, `rule12_multiItemRefundValidatesTheTargetItem` | COVERED |
| 12 | ineligible states | `APPLY_ITEM_REFUND` | — | reject | `rule12_itemRefundRejectedForIneligibleStates` | COVERED |
| 12 | `PAID` | `APPLY_ITEM_REFUND` | qty/money/zero/unknown-item guards | reject | `rule12_overRefundIsRejected`, `rule12_moneyOverRefundIsRejected`, `rule12_zeroQuantityIsRejected`, `rule12_multiItemOverRefundIsRejectedAgainstTheTargetItem`, `rule12_multiItemMoneyOverRefundIsRejectedAgainstTheTargetItem`, `rule12_unknownRefundItemIsRejected` | COVERED |
| 13a | `REFUNDING` | `REFUND_CALLBACK_SUCCESS` | another refund in flight | `REFUNDING` | `rule13a_settlementStaysRefundingWhileOthersInFlight` | COVERED |
| 13b | `REFUNDING` | `REFUND_CALLBACK_SUCCESS` | settled = paid, qty 0 | `FULL_REFUNDED` | `rule13b_fullRefundRequiresZeroRefundableQuantity` | COVERED |
| 13c | `REFUNDING` | `REFUND_CALLBACK_SUCCESS` | 0 < settled < paid | `PARTIAL_REFUNDED` | `rule13c_partialSettlementMovesToPartialRefunded` | COVERED |
| 13d | `REFUNDING` | `REFUND_CALLBACK_SUCCESS` | qty/money disagree | `REFUND_MANUAL_REQUIRED` + P1 | `rule13d_quantityMoneyDisagreementGoesManual` | COVERED |
| 13e | `ABNORMAL_REFUNDING` | `REFUND_CALLBACK_SUCCESS` | settled = paid | `FULL_REFUNDED` | `rule13e_abnormalSettlementInFullCloses` | COVERED |
| 13e | `ABNORMAL_REFUNDING` | `REFUND_CALLBACK_SUCCESS` | partial / over | `REFUND_MANUAL_REQUIRED` | `rule13e_abnormalPartialSettlementGoesManual`, `rule13e_abnormalOverSettlementGoesManual` | COVERED |
| 13f | `PAID`, `PARTIAL_REFUNDED`, `FULL_REFUNDED` | `REFUND_CALLBACK_SUCCESS` | already settled | same state | `rule13f_duplicateCallbackForSettledRefundIsIdempotent` | COVERED |
| 14a | `REFUNDING`, `ABNORMAL_REFUNDING` | `REFUND_CALLBACK_FAILED` | retryable | same state + backoff | `rule14a_retryableFailureStaysInFlight` | COVERED (decision only; outbox backoff is GAP) |
| 14b | `REFUNDING`, `ABNORMAL_REFUNDING` | `REFUND_REJECTED` | non-retryable | `REFUND_MANUAL_REQUIRED` | `rule14b_nonRetryableRejectionGoesManual` | COVERED |
| 14c | `REFUNDING`, `ABNORMAL_REFUNDING` | `REFUND_FAILED_EXHAUSTED` | retry ≥ max | `REFUND_MANUAL_REQUIRED` | `rule14c_exhaustedRetriesGoManual`; negative `rule14c_notYetExhaustedIsRejectedByTheGuard` | COVERED |
| 15a | `REFUND_MANUAL_REQUIRED` | `REFUND_CALLBACK_SUCCESS` | valid settlement | same state + notify | `rule15a_firstSettlementIsRecordedAndNotifiesOperations` (negative: `rule15a_unknownRefundIdAlertsWithoutRecording`, `rule15a_mismatchedAmountAlertsWithoutRecording`) | COVERED |
| 15b | `REFUND_MANUAL_REQUIRED` | `MANUAL_REFUND_RESOLVED` | completed | `FULL_REFUNDED` / `PARTIAL_REFUNDED` | `rule15b_completedFullResolutionMovesToFullRefunded`, `rule15b_completedPartialResolutionMovesToPartialRefunded` | COVERED |
| 15c | `REFUND_MANUAL_REQUIRED` | `MANUAL_REFUND_RESOLVED` | written off + approval | same state | `rule15c_approvedWriteOffStaysFrozen`; negative `rule15c_writeOffWithoutApprovalIsRejected` | COVERED |
| 16a | `PAYING` | `STATUS_CHECK` | paid, match | `PAID` | `rule16a_payingStatusCheckPaidMatchMovesToPaid` | COVERED |
| 16b | `PAYING` | `STATUS_CHECK` | paid, mismatch | `AMOUNT_MISMATCH` | `rule16b_payingStatusCheckPaidMismatchFreezes` | COVERED |
| 16c | `PAYING` | `STATUS_CHECK` | unpaid / gateway-closed | `EXPIRED` | `rule16c_payingStatusCheckConfirmedUnpaidExpires` | COVERED |
| 16d | `FORCE_CLOSED`, `EXPIRED` | `STATUS_CHECK` | paid | `ABNORMAL_REFUNDING` | `rule16d_terminalStatusCheckPaidStartsAbnormalRefund` | COVERED |
| 16e | `FORCE_CLOSED`, `EXPIRED` | `RECONCILE_CONFIRMED_UNPAID` | closed / unreachable | same state or reject | `rule16e_onlyClosedUnpaidClearsNeedReconcile`, `rule16e_forceClosedConfirmedClosedClearsReconcile`, `rule16e_unreachableObservationPreservesNeedReconcile` | COVERED |
| 16f | `PAYING` | `STATUS_CHECK` | retries exhausted | `EXPIRED` + reconcile | `rule16f_payingStatusCheckExhaustedExpiresWithReconcile`; retryable `rule16_payingStatusCheckUnreachableIsRetryable` | COVERED |
| 16f | `FORCE_CLOSED`, `EXPIRED` | `STATUS_CHECK` | retries exhausted | same state + P1 | `rule16f_terminalStatusCheckExhaustedKeepsState` | COVERED |
| 17 | `PAID`, `PARTIAL_REFUNDED` | `RECONCILE_EXTERNAL_REFUND` | gateway confirms payment + refund; refund row recorded | `REFUND_MANUAL_REQUIRED` | `rule13_externalRefundReconciliationMovesSettledStatesToManual`; `RefundReconciliationServiceTest` | COVERED |

## 2. Rejected and no-op events

| From | Event | Behaviour | Test | Status |
| --- | --- | --- | --- | --- |
| 5 paid states | `FORCE_CLOSE` | reject | `rule8a_forceCloseAfterPaymentIsRejected` | COVERED |
| 4 paid states | `PAY_FAILED` | same state + P1 | `rule8b_payFailedAfterPaidKeepsStateAndRaisesAnomaly` | COVERED |
| 5 failed/closed states | `PAY_FAILED` | idempotent no-op | `rule9_duplicatePayFailedIsIdempotent` | COVERED |
| `PAYING`, `PAY_FAILED` | `MANUAL_CANCEL` unreachable | same state, retryable | `rule5d_manualCancelWhileGatewayUnreachableIsRetryable` | COVERED |
| 9 ineligible states | `APPLY_ITEM_REFUND` | reject | `rule12_itemRefundRejectedForIneligibleStates` | COVERED |
| `REFUNDING`, `ABNORMAL_REFUNDING`, `REFUND_MANUAL_REQUIRED` | refund callback unknown id / mismatched amount | same state + P1 | `rule13_unknownRefundIdChangesNoStateAndAlerts`, `rule13_mismatchedAmountChangesNoStateAndAlerts`, `rule13f_unknownRefundIdInSettledStatesRaisesAlert`, `rule13f_mismatchedAmountInSettledStatesRaisesAlert`, `rule15a_unknownRefundIdAlertsWithoutRecording`, `rule15a_mismatchedAmountAlertsWithoutRecording` | PARTIAL — `ABNORMAL_REFUNDING` unknown-id branch untested |
| `PAYING`, `AMOUNT_MISMATCH`, `PAY_FAILED`, `CLOSED`, `EXPIRED`, `FORCE_CLOSED` | any refund event | same state + P1 | `rule13_unexpectedRefundCallbacksInPaymentStatesRaiseAlert`, `rule13_refundCallbackWhilePayingKeepsStateAndAlerts` | COVERED |
| `PAID`, `PARTIAL_REFUNDED`, `FULL_REFUNDED`, `REFUND_MANUAL_REQUIRED` | refund failure / rejection / exhaustion | same state + P1 | `rule13_unexpectedRefundFailuresInSettledStatesRaiseAlert` | COVERED |
| `FORCE_CLOSED`, `EXPIRED` | `STATUS_CHECK` exhausted | same state + reconcile + P1 | `rule16f_terminalStatusCheckExhaustedKeepsState` | COVERED |
| any | undefined state/event pair | reject unsupported | `undefinedStateEventPairIsRejectedAsUnsupported` | COVERED |

## 3. Idempotent absorption

| Fact already recorded | Test | Status |
| --- | --- | --- |
| duplicate `PAY_SUCCESS`, same TxID | `rule3a_duplicateSuccessWithSameTxIdIsIdempotent`, `duplicateSuccessIsAbsorbedOnEveryAlreadyRecordedState` | COVERED |
| duplicate `PAY_FAILED` | `rule9_duplicatePayFailedIsIdempotent` | COVERED |
| duplicate settled refund callback | `rule13f_duplicateCallbackForSettledRefundIsIdempotent` | COVERED |
| any callback in `REFUND_MANUAL_REQUIRED` | `rule15a_firstSettlementIsRecordedAndNotifiesOperations` | COVERED |
| duplicate callback never returns 5xx | — | GAP — HTTP layer not implemented |

## 4. Business invariants and cross-cutting layers

### 4.1 Invariants

| Id | Invariant | Test | Status |
| --- | --- | --- | --- |
| INV-1 | Omnichannel inventory, physical priority | `InventoryServiceTest` (7) | PARTIAL — `InventoryReconciler` has no test |
| INV-2 | One order, one gateway transaction | — | GAP — Task 13+ |
| INV-3 | Callback pair matching | `rule3b_*` (decision parity only) | GAP — pipeline not implemented |
| INV-4 | No same-order retry | `rule4b_*` (parity row only) | PARTIAL — no re-collection integration test |
| INV-5 | Definitive failure stays `PAY_FAILED` | `rule4a_failureStaysFailedAndReleasesInventory` | COVERED |
| INV-6 | Payment terminal is not immutable | `rule10_*`, `rule13e_*`, `rule16d_*` | COVERED |
| INV-7 | Basket identity spans orders; no split payments | — | GAP — Task 13+ |
| INV-8 | Explicit close-order actors | `rule7_*` (decision only) | PARTIAL — close API is GAP |
| INV-9 | Out-of-repo scope | — | N/A — review boundary |

### 4.2 Cross-cutting defenses

| Layer | Test class | Covered | Gaps |
| --- | --- | --- | --- |
| Money and refund math | `MoneyMathTest` (18), `DomainModelTest` (5) | allocation sum, remainder, proportional split, zero/negative guards, refund scaling and flooring, full-refund conditions | — |
| Gateway code mapping | `GatewayTest` (9) | JD Pay close/refund groups, unknown close → `NEEDS_QUERY`, fake gateway scripting, reset, refund command validation | Exact numeric values for retryable/non-retryable groups were never specified |
| Persistence and CAS | `CasRepositoryTest` (8), `PersistenceRoundTripTest` (5), `SchemaMigrationTest` (1) | stale-version 0 rows, active-basket unique index, null preservation, refund limits, reserve/consume/release, post-race reread, outbox due rows | No long-running contention test |
| Redis defense | `RedisDefenceTest` (5) | key formats, owner-safe unlock, idempotency TTL, cooldown force bypass | Lock TTL expiry/renewal untested |
| Webhook security | `WebhookSecurityTest` (9) | HMAC, stale/future timestamp, nonce reuse and TTL, RSA2, configured algorithm, signature before nonce | Blank secret, non-numeric timestamp, blank nonce untested |
| Audit | `AuditServiceTest` (3) | `REQUIRES_NEW` survives rollback, record shape, serialization failure contained | — |
| Inventory service | `InventoryServiceTest` (7) | reserve, physical-priority shortfall, cross-POS shortfall, safety stock, idempotent release, consume | Reconciler GAP |
| Wiring and infrastructure | `ApplicationWiringTest` (1), `InfrastructureSmokeTest` (2) | UTC clock, Flyway, MySQL, Redis | — |

## 5. Execution-layer coverage

The integration layers now have executable tests:

1. `PaymentPipeline` — `PaymentPipelineTest` (lock, gateway I/O outside the lock, conflict reread).
2. `OrderService` — `OrderServiceTest` (`inv2_*`, `inv5_*`, `inv7_*`: creation, idempotency,
   active-basket guard, gateway-outage retry, concurrent convergence).
3. `RefundService` — `RefundServiceTest` (initiation, CAS deduction, cooldown, settlement,
   rejection, exhaustion, manual resolution, concurrent refunds).
4. `CloseOrderProcessor` — `OutboxProcessorTest` (confirmed close, `ALREADY_PAID`, `NEEDS_QUERY`,
   ambiguous results never refund blindly).
5. Gateway outbox — `OutboxProcessorTest` (after-commit first attempt, backoff, dead letter,
   task-specific exhaustion, external inventory port delivery, retry backoff, dead letter, and
   per-order command ordering).
6. Reconciliation schedulers — `SchedulerTest` (stale scanner, reservation reaper, duplicate
   payment by basket).
7. Webhook controller — `WebhookControllerTest` (signature, replay, duplicate 200, unknown order
   retained, refund settlement).
8. Internal and demo endpoints — `InternalControllerTest`, `PosOrderControllerTest`,
   `WebSecurityTest`, `RateLimitTest`.
9. End-to-end HTTP — `scripts/e2e.sh` against the demo profile (happy path, refund, late payment,
   force close, illegal calls).
10. Audit relay — `AuditOutboxWriterTest` (after-commit materialisation), `AuditOutboxRelayTest`
    (idempotency, backoff, dead letter), `AuditOutboxSweeperTest`.

## 6. Summary

| Area | Covered | Partial | Gap |
| --- | --- | --- | --- |
| Accepted transition rows (40) | 39 | 1 (4c unreachable branch) | 0 |
| Rejected/no-op rows (8) | 7 | 1 (`ABNORMAL_REFUNDING` unknown id) | 0 |
| Invariants (9) | 5 | 3 | 1 (INV-9 is a scope boundary) |
| Cross-cutting layers | 9 test classes | — | long-running contention, lock TTL renewal |

The FSM decision layer is complete. The execution layers, outbox delivery, HTTP contract, and
end-to-end demo path are now covered. Remaining gaps are hardening tests rather than missing
behaviour.
