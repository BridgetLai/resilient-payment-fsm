package com.resilientpay.payment.fsm;

import static com.resilientpay.payment.domain.context.ManualResolutionOutcome.REFUND_COMPLETED;
import static com.resilientpay.payment.domain.context.ManualResolutionOutcome.WRITTEN_OFF;
import static com.resilientpay.payment.domain.order.ObservationStatus.UNPAID;
import static com.resilientpay.payment.domain.order.ObservationStatus.UNREACHABLE;
import static com.resilientpay.payment.domain.order.OrderEvent.APPLY_ITEM_REFUND;
import static com.resilientpay.payment.domain.order.OrderEvent.MANUAL_REFUND_RESOLVED;
import static com.resilientpay.payment.domain.order.OrderEvent.RECONCILE_CONFIRMED_UNPAID;
import static com.resilientpay.payment.domain.order.OrderEvent.RECONCILE_EXTERNAL_REFUND;
import static com.resilientpay.payment.domain.order.OrderEvent.REFUND_CALLBACK_FAILED;
import static com.resilientpay.payment.domain.order.OrderEvent.REFUND_CALLBACK_SUCCESS;
import static com.resilientpay.payment.domain.order.OrderEvent.REFUND_FAILED_EXHAUSTED;
import static com.resilientpay.payment.domain.order.OrderEvent.REFUND_REJECTED;
import static com.resilientpay.payment.domain.order.OrderEvent.STATUS_CHECK;
import static com.resilientpay.payment.domain.order.OrderState.ABNORMAL_REFUNDING;
import static com.resilientpay.payment.domain.order.OrderState.AMOUNT_MISMATCH;
import static com.resilientpay.payment.domain.order.OrderState.CLOSED;
import static com.resilientpay.payment.domain.order.OrderState.EXPIRED;
import static com.resilientpay.payment.domain.order.OrderState.FORCE_CLOSED;
import static com.resilientpay.payment.domain.order.OrderState.FULL_REFUNDED;
import static com.resilientpay.payment.domain.order.OrderState.PAID;
import static com.resilientpay.payment.domain.order.OrderState.PARTIAL_REFUNDED;
import static com.resilientpay.payment.domain.order.OrderState.PAYING;
import static com.resilientpay.payment.domain.order.OrderState.PAY_FAILED;
import static com.resilientpay.payment.domain.order.OrderState.REFUNDING;
import static com.resilientpay.payment.domain.order.OrderState.REFUND_MANUAL_REQUIRED;
import static com.resilientpay.payment.fsm.ActionType.ALLOCATE_PAID_AMOUNT;
import static com.resilientpay.payment.fsm.ActionType.AUDIT;
import static com.resilientpay.payment.fsm.ActionType.CONSUME_INVENTORY;
import static com.resilientpay.payment.fsm.ActionType.ENQUEUE_REFUND;
import static com.resilientpay.payment.fsm.ActionType.RAISE_ALERT;
import static com.resilientpay.payment.fsm.ActionType.RECORD_REFUND_SETTLEMENT;
import static com.resilientpay.payment.fsm.ActionType.RELEASE_INVENTORY;
import static com.resilientpay.payment.fsm.ActionType.SET_RECONCILE;
import static com.resilientpay.payment.fsm.TransitionContextFixture.ctx;
import static com.resilientpay.payment.fsm.TransitionContextFixture.itemSnapshot;
import static com.resilientpay.payment.fsm.TransitionKind.ACCEPT;
import static com.resilientpay.payment.fsm.TransitionKind.ANOMALY_ALERT;
import static com.resilientpay.payment.fsm.TransitionKind.IDEMPOTENT;
import static com.resilientpay.payment.fsm.TransitionKind.NEEDS_QUERY;
import static com.resilientpay.payment.fsm.TransitionKind.RETRYABLE;
import static com.resilientpay.payment.fsm.TransitionOutcome.MOVE;
import static com.resilientpay.payment.fsm.TransitionOutcome.REJECT;
import static com.resilientpay.payment.fsm.TransitionOutcome.SAME_STATE;
import static org.assertj.core.api.Assertions.assertThat;

import com.resilientpay.payment.domain.order.ObservationStatus;
import com.resilientpay.payment.domain.order.OrderState;
import java.util.List;
import org.junit.jupiter.api.Test;

class RefundTransitionMatrixTest {

    private final FsmEngine engine = new FsmEngine(new OrderTransitionTable().build());

    // Rule 12: strict post-payment item refund initiation.

    @Test
    void rule12_overRefundIsRejected() {
        var decision = engine.decide(PAID, APPLY_ITEM_REFUND, ctx()
                .item(1, 4800)
                .applyQty(2).refundAmount(9600).build());
        assertThat(decision.outcome()).isEqualTo(REJECT);
    }

    @Test
    void rule12_moneyOverRefundIsRejected() {
        var decision = engine.decide(PAID, APPLY_ITEM_REFUND, ctx()
                .item(2, 4800)
                .applyQty(1).refundAmount(9600).build());
        assertThat(decision.outcome()).isEqualTo(REJECT);
        assertThat(decision.target()).isEqualTo(PAID);
    }

    @Test
    void rule12_zeroQuantityIsRejected() {
        var decision = engine.decide(PAID, APPLY_ITEM_REFUND, ctx()
                .item(2, 12800)
                .applyQty(0).refundAmount(6400).build());
        assertThat(decision.outcome()).isEqualTo(REJECT);
    }

    @Test
    void rule12_itemRefundStartsRefundingFromEligibleStates() {
        for (OrderState from : List.of(PAID, PARTIAL_REFUNDED, REFUNDING)) {
            var decision = engine.decide(from, APPLY_ITEM_REFUND, ctx()
                    .item(2, 12800)
                    .applyQty(1).refundAmount(6400).build());
            assertThat(decision.outcome()).isEqualTo(MOVE);
            assertThat(decision.kind()).isEqualTo(ACCEPT);
            assertThat(decision.target()).isEqualTo(REFUNDING);
            assertThat(decision.actions()).contains(ENQUEUE_REFUND, AUDIT);
        }
    }

    @Test
    void rule12_multiItemRefundValidatesTheTargetItem() {
        var decision = engine.decide(PAID, APPLY_ITEM_REFUND, ctx()
                .items(itemSnapshot(501, 0, 0), itemSnapshot(502, 2, 12800))
                .refundItemId(502L)
                .applyQty(1).refundAmount(6400).build());
        assertThat(decision.outcome()).isEqualTo(MOVE);
        assertThat(decision.target()).isEqualTo(REFUNDING);
        assertThat(decision.actions()).contains(ENQUEUE_REFUND);
    }

    @Test
    void rule12_multiItemOverRefundIsRejectedAgainstTheTargetItem() {
        // Item 501 has ample quantity and money; the old first-item lookup would wrongly accept it.
        var decision = engine.decide(PAID, APPLY_ITEM_REFUND, ctx()
                .items(itemSnapshot(501, 5, 32000), itemSnapshot(502, 2, 12800))
                .refundItemId(502L)
                .applyQty(3).refundAmount(19200).build());
        assertThat(decision.outcome()).isEqualTo(REJECT);
        assertThat(decision.target()).isEqualTo(PAID);
    }

    @Test
    void rule12_multiItemMoneyOverRefundIsRejectedAgainstTheTargetItem() {
        var decision = engine.decide(PAID, APPLY_ITEM_REFUND, ctx()
                .items(itemSnapshot(501, 5, 32000), itemSnapshot(502, 2, 4800))
                .refundItemId(502L)
                .applyQty(1).refundAmount(9600).build());
        assertThat(decision.outcome()).isEqualTo(REJECT);
        assertThat(decision.target()).isEqualTo(PAID);
    }

    @Test
    void rule12_unknownRefundItemIsRejected() {
        var decision = engine.decide(PAID, APPLY_ITEM_REFUND, ctx()
                .items(itemSnapshot(501, 2, 12800))
                .refundItemId(999L)
                .applyQty(1).refundAmount(6400).build());
        assertThat(decision.outcome()).isEqualTo(REJECT);
    }

    @Test
    void rule12_itemRefundRejectedForIneligibleStates() {
        for (OrderState from : List.of(
                PAYING,
                AMOUNT_MISMATCH,
                PAY_FAILED,
                OrderState.CLOSED,
                EXPIRED,
                FORCE_CLOSED,
                ABNORMAL_REFUNDING,
                FULL_REFUNDED,
                REFUND_MANUAL_REQUIRED)) {
            var decision = engine.decide(from, APPLY_ITEM_REFUND, ctx()
                    .item(2, 12800)
                    .applyQty(1).refundAmount(6400).build());
            assertThat(decision.outcome()).isEqualTo(REJECT);
            assertThat(decision.target()).isEqualTo(from);
        }
    }

    // Rule 13: refund settlement callback closure.

    @Test
    void rule13b_fullRefundRequiresZeroRefundableQuantity() {
        var decision = engine.decide(REFUNDING, REFUND_CALLBACK_SUCCESS, ctx()
                .settledRefund(12800).paidAmount(12800).refundableQty(0).build());
        assertThat(decision.target()).isEqualTo(FULL_REFUNDED);
        assertThat(decision.outcome()).isEqualTo(MOVE);
    }

    @Test
    void rule13c_partialSettlementMovesToPartialRefunded() {
        var decision = engine.decide(REFUNDING, REFUND_CALLBACK_SUCCESS, ctx()
                .settledRefund(6400).paidAmount(12800).refundableQty(1).build());
        assertThat(decision.outcome()).isEqualTo(MOVE);
        assertThat(decision.target()).isEqualTo(PARTIAL_REFUNDED);
    }

    @Test
    void rule13_externalRefundReconciliationMovesSettledStatesToManual() {
        for (OrderState from : List.of(PAID, PARTIAL_REFUNDED)) {
            var decision = engine.decide(from, RECONCILE_EXTERNAL_REFUND, ctx().build());
            assertThat(decision.outcome()).isEqualTo(MOVE);
            assertThat(decision.target()).isEqualTo(REFUND_MANUAL_REQUIRED);
            assertThat(decision.actions()).contains(SET_RECONCILE, RAISE_ALERT, AUDIT);
        }
    }

    @Test
    void rule13_unexpectedRefundCallbacksInPaymentStatesRaiseAlert() {
        for (OrderState from :
                List.of(PAYING, AMOUNT_MISMATCH, PAY_FAILED, CLOSED, EXPIRED, FORCE_CLOSED)) {
            for (var event :
                    List.of(
                            REFUND_CALLBACK_SUCCESS,
                            REFUND_CALLBACK_FAILED,
                            REFUND_REJECTED,
                            REFUND_FAILED_EXHAUSTED)) {
                var decision = engine.decide(from, event, ctx().build());
                assertThat(decision.outcome()).isEqualTo(SAME_STATE);
                assertThat(decision.kind()).isEqualTo(ANOMALY_ALERT);
                assertThat(decision.target()).isEqualTo(from);
                assertThat(decision.actions()).contains(RAISE_ALERT);
            }
        }
    }

    @Test
    void rule13_unexpectedRefundFailuresInSettledStatesRaiseAlert() {
        for (OrderState from :
                List.of(PAID, PARTIAL_REFUNDED, FULL_REFUNDED, REFUND_MANUAL_REQUIRED)) {
            for (var event :
                    List.of(
                            REFUND_CALLBACK_FAILED,
                            REFUND_REJECTED,
                            REFUND_FAILED_EXHAUSTED)) {
                var decision = engine.decide(from, event, ctx().build());
                assertThat(decision.outcome()).isEqualTo(SAME_STATE);
                assertThat(decision.kind()).isEqualTo(ANOMALY_ALERT);
                assertThat(decision.target()).isEqualTo(from);
                assertThat(decision.actions()).contains(RAISE_ALERT);
            }
        }
    }

    @Test
    void rule13a_settlementStaysRefundingWhileOthersInFlight() {
        var decision = engine.decide(REFUNDING, REFUND_CALLBACK_SUCCESS, ctx()
                .settledRefund(6400)
                .otherInFlightRefund(6400)
                .paidAmount(12800)
                .refundableQty(1)
                .build());
        assertThat(decision.outcome()).isEqualTo(SAME_STATE);
        assertThat(decision.kind()).isEqualTo(ACCEPT);
        assertThat(decision.target()).isEqualTo(REFUNDING);
    }

    @Test
    void rule13d_quantityMoneyDisagreementGoesManual() {
        var decision = engine.decide(REFUNDING, REFUND_CALLBACK_SUCCESS, ctx()
                .settledRefund(12800).paidAmount(12800).refundableQty(1).build());
        assertThat(decision.target()).isEqualTo(REFUND_MANUAL_REQUIRED);
        assertThat(decision.actions()).contains(RAISE_ALERT);
    }

    @Test
    void rule13_unknownRefundIdChangesNoStateAndAlerts() {
        var decision = engine.decide(REFUNDING, REFUND_CALLBACK_SUCCESS, ctx()
                .settledRefund(12800)
                .refundId("unknown")
                .paidAmount(12800)
                .refundableQty(0)
                .build());
        assertThat(decision.outcome()).isEqualTo(SAME_STATE);
        assertThat(decision.kind()).isEqualTo(ANOMALY_ALERT);
        assertThat(decision.target()).isEqualTo(REFUNDING);
        assertThat(decision.actions()).contains(RAISE_ALERT);
    }

    @Test
    void rule13_mismatchedAmountChangesNoStateAndAlerts() {
        var decision = engine.decide(REFUNDING, REFUND_CALLBACK_SUCCESS, ctx()
                .settledRefund(12800)
                .refundAmount(6400)
                .paidAmount(12800)
                .refundableQty(0)
                .build());
        assertThat(decision.outcome()).isEqualTo(SAME_STATE);
        assertThat(decision.kind()).isEqualTo(ANOMALY_ALERT);
        assertThat(decision.target()).isEqualTo(REFUNDING);
        assertThat(decision.actions()).contains(RAISE_ALERT);
    }

    @Test
    void rule13e_abnormalSettlementInFullCloses() {
        var decision = engine.decide(ABNORMAL_REFUNDING, REFUND_CALLBACK_SUCCESS, ctx()
                .settledRefund(12800).paidAmount(12800).build());
        assertThat(decision.outcome()).isEqualTo(MOVE);
        assertThat(decision.target()).isEqualTo(FULL_REFUNDED);
    }

    @Test
    void rule13e_abnormalPartialSettlementGoesManual() {
        var decision = engine.decide(ABNORMAL_REFUNDING, REFUND_CALLBACK_SUCCESS, ctx()
                .settledRefund(6400).paidAmount(12800).build());
        assertThat(decision.outcome()).isEqualTo(MOVE);
        assertThat(decision.target()).isEqualTo(REFUND_MANUAL_REQUIRED);
        assertThat(decision.actions()).contains(RAISE_ALERT);
    }

    @Test
    void rule13e_abnormalOverSettlementGoesManual() {
        var decision = engine.decide(ABNORMAL_REFUNDING, REFUND_CALLBACK_SUCCESS, ctx()
                .settledRefund(14000).paidAmount(12800).build());
        assertThat(decision.target()).isEqualTo(REFUND_MANUAL_REQUIRED);
        assertThat(decision.actions()).contains(RAISE_ALERT);
    }

    @Test
    void rule13f_duplicateCallbackForSettledRefundIsIdempotent() {
        for (OrderState from : List.of(PAID, PARTIAL_REFUNDED, FULL_REFUNDED)) {
            var decision = engine.decide(from, REFUND_CALLBACK_SUCCESS, ctx()
                    .priorSettledRefund(12800)
                    .refundId("RF-1")
                    .refundAmount(12800)
                    .build());
            assertThat(decision.outcome()).isEqualTo(SAME_STATE);
            assertThat(decision.kind()).isEqualTo(IDEMPOTENT);
            assertThat(decision.target()).isEqualTo(from);
            assertThat(decision.actions()).containsOnly(AUDIT);
        }
    }

    @Test
    void rule13f_unknownRefundIdInSettledStatesRaisesAlert() {
        for (OrderState from : List.of(PAID, PARTIAL_REFUNDED, FULL_REFUNDED)) {
            var decision = engine.decide(from, REFUND_CALLBACK_SUCCESS, ctx()
                    .refundId("unknown")
                    .refundAmount(12800)
                    .build());
            assertThat(decision.outcome()).isEqualTo(SAME_STATE);
            assertThat(decision.kind()).isEqualTo(ANOMALY_ALERT);
            assertThat(decision.target()).isEqualTo(from);
            assertThat(decision.actions()).contains(RAISE_ALERT);
        }
    }

    @Test
    void rule13f_mismatchedAmountInSettledStatesRaisesAlert() {
        for (OrderState from : List.of(PAID, PARTIAL_REFUNDED, FULL_REFUNDED)) {
            var decision = engine.decide(from, REFUND_CALLBACK_SUCCESS, ctx()
                    .priorSettledRefund(12800)
                    .refundId("RF-1")
                    .refundAmount(6400)
                    .build());
            assertThat(decision.outcome()).isEqualTo(SAME_STATE);
            assertThat(decision.kind()).isEqualTo(ANOMALY_ALERT);
            assertThat(decision.target()).isEqualTo(from);
            assertThat(decision.actions()).contains(RAISE_ALERT);
        }
    }

    // Rule 14: retry, non-retryable rejection, and exhaustion.

    @Test
    void rule14a_retryableFailureStaysInFlight() {
        for (OrderState from : List.of(REFUNDING, ABNORMAL_REFUNDING)) {
            var decision = engine.decide(from, REFUND_CALLBACK_FAILED, ctx().build());
            assertThat(decision.outcome()).isEqualTo(SAME_STATE);
            assertThat(decision.kind()).isEqualTo(RETRYABLE);
            assertThat(decision.target()).isEqualTo(from);
            assertThat(decision.actions()).contains(AUDIT);
        }
    }

    @Test
    void rule14b_nonRetryableRejectionGoesManual() {
        for (OrderState from : List.of(REFUNDING, ABNORMAL_REFUNDING)) {
            var decision = engine.decide(from, REFUND_REJECTED, ctx().build());
            assertThat(decision.outcome()).isEqualTo(MOVE);
            assertThat(decision.target()).isEqualTo(REFUND_MANUAL_REQUIRED);
            assertThat(decision.actions()).contains(RAISE_ALERT);
        }
    }

    @Test
    void rule14c_exhaustedRetriesGoManual() {
        for (OrderState from : List.of(REFUNDING, ABNORMAL_REFUNDING)) {
            var decision = engine.decide(from, REFUND_FAILED_EXHAUSTED, ctx()
                    .retryCount(6).maxRetryCount(6).build());
            assertThat(decision.outcome()).isEqualTo(MOVE);
            assertThat(decision.target()).isEqualTo(REFUND_MANUAL_REQUIRED);
            assertThat(decision.actions()).contains(RAISE_ALERT);
        }
    }

    @Test
    void rule14c_notYetExhaustedIsRejectedByTheGuard() {
        var decision = engine.decide(REFUNDING, REFUND_FAILED_EXHAUSTED, ctx()
                .retryCount(1).maxRetryCount(6).build());
        assertThat(decision.outcome()).isEqualTo(REJECT);
        assertThat(decision.reason()).isEqualTo(FsmEngine.NO_MATCHING_GUARD);
    }

    // Rule 15: manual refund resolution.

    @Test
    void rule15a_firstSettlementIsRecordedAndNotifiesOperations() {
        var decision = engine.decide(REFUND_MANUAL_REQUIRED, REFUND_CALLBACK_SUCCESS, ctx()
                .settledRefund(12800)
                .build());
        assertThat(decision.outcome()).isEqualTo(SAME_STATE);
        assertThat(decision.kind()).isEqualTo(ACCEPT);
        assertThat(decision.target()).isEqualTo(REFUND_MANUAL_REQUIRED);
        assertThat(decision.actions())
                .contains(RECORD_REFUND_SETTLEMENT, RAISE_ALERT, AUDIT);
    }

    @Test
    void rule15a_unknownRefundIdAlertsWithoutRecording() {
        var decision = engine.decide(REFUND_MANUAL_REQUIRED, REFUND_CALLBACK_SUCCESS, ctx()
                .refundId("unknown")
                .refundAmount(12800)
                .build());
        assertThat(decision.outcome()).isEqualTo(SAME_STATE);
        assertThat(decision.kind()).isEqualTo(ANOMALY_ALERT);
        assertThat(decision.target()).isEqualTo(REFUND_MANUAL_REQUIRED);
        assertThat(decision.actions()).contains(RAISE_ALERT).doesNotContain(
                RECORD_REFUND_SETTLEMENT);
    }

    @Test
    void rule15a_mismatchedAmountAlertsWithoutRecording() {
        var decision = engine.decide(REFUND_MANUAL_REQUIRED, REFUND_CALLBACK_SUCCESS, ctx()
                .settledRefund(12800)
                .refundAmount(6400)
                .build());
        assertThat(decision.outcome()).isEqualTo(SAME_STATE);
        assertThat(decision.kind()).isEqualTo(ANOMALY_ALERT);
        assertThat(decision.actions()).contains(RAISE_ALERT).doesNotContain(
                RECORD_REFUND_SETTLEMENT);
    }

    @Test
    void rule15b_completedFullResolutionMovesToFullRefunded() {
        var decision = engine.decide(REFUND_MANUAL_REQUIRED, MANUAL_REFUND_RESOLVED, ctx()
                .priorSettledRefund(12800)
                .paidAmount(12800)
                .manualResolution(REFUND_COMPLETED)
                .build());
        assertThat(decision.outcome()).isEqualTo(MOVE);
        assertThat(decision.target()).isEqualTo(FULL_REFUNDED);
    }

    @Test
    void rule15b_completedPartialResolutionMovesToPartialRefunded() {
        var decision = engine.decide(REFUND_MANUAL_REQUIRED, MANUAL_REFUND_RESOLVED, ctx()
                .priorSettledRefund(6400)
                .paidAmount(12800)
                .manualResolution(REFUND_COMPLETED)
                .build());
        assertThat(decision.outcome()).isEqualTo(MOVE);
        assertThat(decision.target()).isEqualTo(PARTIAL_REFUNDED);
    }

    @Test
    void rule15c_approvedWriteOffStaysFrozen() {
        var decision = engine.decide(REFUND_MANUAL_REQUIRED, MANUAL_REFUND_RESOLVED, ctx()
                .manualResolution(WRITTEN_OFF)
                .approvalValid(true)
                .build());
        assertThat(decision.outcome()).isEqualTo(SAME_STATE);
        assertThat(decision.target()).isEqualTo(REFUND_MANUAL_REQUIRED);
    }

    @Test
    void rule15c_writeOffWithoutApprovalIsRejected() {
        var decision = engine.decide(REFUND_MANUAL_REQUIRED, MANUAL_REFUND_RESOLVED, ctx()
                .manualResolution(WRITTEN_OFF)
                .approvalValid(false)
                .build());
        assertThat(decision.outcome()).isEqualTo(REJECT);
        assertThat(decision.reason()).isEqualTo(FsmEngine.NO_MATCHING_GUARD);
    }

    // Rule 16: reconciliation lifecycle.

    @Test
    void rule16a_payingStatusCheckPaidMatchMovesToPaid() {
        var decision = engine.decide(PAYING, STATUS_CHECK,
                ctx().observation(ObservationStatus.PAID).amountMatch(true).build());
        assertThat(decision.outcome()).isEqualTo(MOVE);
        assertThat(decision.target()).isEqualTo(PAID);
        assertThat(decision.actions()).contains(ALLOCATE_PAID_AMOUNT, CONSUME_INVENTORY);
    }

    @Test
    void rule16b_payingStatusCheckPaidMismatchFreezes() {
        var decision = engine.decide(PAYING, STATUS_CHECK,
                ctx().observation(ObservationStatus.PAID).amountMatch(false).build());
        assertThat(decision.outcome()).isEqualTo(MOVE);
        assertThat(decision.target()).isEqualTo(AMOUNT_MISMATCH);
        assertThat(decision.actions()).contains(RAISE_ALERT);
    }

    @Test
    void rule16c_payingStatusCheckConfirmedUnpaidExpires() {
        for (ObservationStatus observation : List.of(UNPAID, ObservationStatus.CLOSED)) {
            var decision = engine.decide(PAYING, STATUS_CHECK,
                    ctx().observation(observation).build());
            assertThat(decision.outcome()).isEqualTo(MOVE);
            assertThat(decision.target()).isEqualTo(EXPIRED);
            assertThat(decision.actions()).contains(RELEASE_INVENTORY);
        }
    }

    @Test
    void rule16_payingStatusCheckUnreachableIsRetryable() {
        var decision = engine.decide(PAYING, STATUS_CHECK,
                ctx().observation(UNREACHABLE).retryCount(0).maxRetryCount(6).build());
        assertThat(decision.outcome()).isEqualTo(SAME_STATE);
        assertThat(decision.kind()).isEqualTo(RETRYABLE);
        assertThat(decision.target()).isEqualTo(PAYING);
    }

    @Test
    void rule16f_payingStatusCheckExhaustedExpiresWithReconcile() {
        var decision = engine.decide(PAYING, STATUS_CHECK,
                ctx().observation(UNREACHABLE).retryCount(6).maxRetryCount(6).build());
        assertThat(decision.outcome()).isEqualTo(MOVE);
        assertThat(decision.kind()).isEqualTo(NEEDS_QUERY);
        assertThat(decision.target()).isEqualTo(EXPIRED);
        assertThat(decision.actions()).contains(RELEASE_INVENTORY, RAISE_ALERT);
    }

    @Test
    void rule16d_terminalStatusCheckPaidStartsAbnormalRefund() {
        for (OrderState from : List.of(FORCE_CLOSED, EXPIRED)) {
            var decision = engine.decide(from, STATUS_CHECK,
                    ctx().observation(ObservationStatus.PAID).build());
            assertThat(decision.outcome()).isEqualTo(MOVE);
            assertThat(decision.target()).isEqualTo(ABNORMAL_REFUNDING);
            assertThat(decision.actions()).contains(ENQUEUE_REFUND, RELEASE_INVENTORY);
        }
    }

    @Test
    void rule16f_terminalStatusCheckExhaustedKeepsState() {
        for (OrderState from : List.of(FORCE_CLOSED, EXPIRED)) {
            var decision = engine.decide(from, STATUS_CHECK, ctx()
                    .observation(UNREACHABLE).retryCount(6).maxRetryCount(6).build());
            assertThat(decision.outcome()).isEqualTo(SAME_STATE);
            assertThat(decision.kind()).isEqualTo(NEEDS_QUERY);
            assertThat(decision.target()).isEqualTo(from);
            assertThat(decision.actions()).contains(RAISE_ALERT);
        }
    }

    @Test
    void rule16e_onlyClosedUnpaidClearsNeedReconcile() {
        var open = engine.decide(EXPIRED, RECONCILE_CONFIRMED_UNPAID,
                ctx().observation(UNPAID).build());
        var closed = engine.decide(EXPIRED, RECONCILE_CONFIRMED_UNPAID,
                ctx().observation(ObservationStatus.CLOSED).build());
        assertThat(open.outcome()).isEqualTo(REJECT);
        assertThat(closed.outcome()).isEqualTo(SAME_STATE);
    }

    @Test
    void rule16e_forceClosedConfirmedClosedClearsReconcile() {
        var decision = engine.decide(FORCE_CLOSED, RECONCILE_CONFIRMED_UNPAID,
                ctx().observation(ObservationStatus.CLOSED).build());
        assertThat(decision.outcome()).isEqualTo(SAME_STATE);
        assertThat(decision.kind()).isEqualTo(ACCEPT);
        assertThat(decision.target()).isEqualTo(FORCE_CLOSED);
    }

    @Test
    void rule16e_unreachableObservationPreservesNeedReconcile() {
        var decision = engine.decide(EXPIRED, RECONCILE_CONFIRMED_UNPAID,
                ctx().observation(UNREACHABLE).build());
        assertThat(decision.outcome()).isEqualTo(REJECT);
        assertThat(decision.target()).isEqualTo(EXPIRED);
    }
}
