package com.resilientpay.payment.fsm;

import static com.resilientpay.payment.domain.order.ObservationStatus.UNPAID;
import static com.resilientpay.payment.domain.order.ObservationStatus.UNREACHABLE;
import static com.resilientpay.payment.domain.order.OrderEvent.EXPIRE;
import static com.resilientpay.payment.domain.order.OrderEvent.FORCE_CLOSE;
import static com.resilientpay.payment.domain.order.OrderEvent.MANUAL_CANCEL;
import static com.resilientpay.payment.domain.order.OrderEvent.PAY_SUCCESS;
import static com.resilientpay.payment.domain.order.OrderEvent.RESOLVE_MISMATCH;
import static com.resilientpay.payment.domain.order.OrderEvent.RETRY_PAYMENT;
import static com.resilientpay.payment.domain.order.OrderState.ABNORMAL_REFUNDING;
import static com.resilientpay.payment.domain.order.OrderState.AMOUNT_MISMATCH;
import static com.resilientpay.payment.domain.order.OrderState.CLOSED;
import static com.resilientpay.payment.domain.order.OrderState.EXPIRED;
import static com.resilientpay.payment.domain.order.OrderState.FORCE_CLOSED;
import static com.resilientpay.payment.domain.order.OrderState.FULL_REFUNDED;
import static com.resilientpay.payment.domain.order.OrderState.PARTIAL_REFUNDED;
import static com.resilientpay.payment.domain.order.OrderState.PAID;
import static com.resilientpay.payment.domain.order.OrderState.PAYING;
import static com.resilientpay.payment.domain.order.OrderState.REFUNDING;
import static com.resilientpay.payment.domain.order.OrderState.REFUND_MANUAL_REQUIRED;
import static com.resilientpay.payment.fsm.ActionType.ALLOCATE_PAID_AMOUNT;
import static com.resilientpay.payment.fsm.ActionType.AUDIT;
import static com.resilientpay.payment.fsm.ActionType.CONSUME_INVENTORY;
import static com.resilientpay.payment.fsm.ActionType.ENQUEUE_CLOSE_ORDER;
import static com.resilientpay.payment.fsm.ActionType.ENQUEUE_REFUND;
import static com.resilientpay.payment.fsm.ActionType.ENQUEUE_STATUS_CHECK;
import static com.resilientpay.payment.fsm.ActionType.RAISE_ALERT;
import static com.resilientpay.payment.fsm.ActionType.REFRESH_READ_CACHE;
import static com.resilientpay.payment.fsm.ActionType.RELEASE_INVENTORY;
import static com.resilientpay.payment.fsm.TransitionContextFixture.ctx;
import static com.resilientpay.payment.fsm.TransitionKind.ACCEPT;
import static com.resilientpay.payment.fsm.TransitionKind.ANOMALY_ALERT;
import static com.resilientpay.payment.fsm.TransitionKind.DUPLICATE_PAYMENT_ALERT;
import static com.resilientpay.payment.fsm.TransitionKind.IDEMPOTENT;
import static com.resilientpay.payment.fsm.TransitionKind.NEEDS_QUERY;
import static com.resilientpay.payment.fsm.TransitionKind.RETRYABLE;
import static com.resilientpay.payment.fsm.TransitionOutcome.MOVE;
import static com.resilientpay.payment.fsm.TransitionOutcome.REJECT;
import static com.resilientpay.payment.fsm.TransitionOutcome.SAME_STATE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.resilientpay.payment.domain.order.ObservationStatus;
import com.resilientpay.payment.domain.order.OrderEvent;
import com.resilientpay.payment.domain.order.OrderState;
import java.util.List;
import org.junit.jupiter.api.Test;
class PaymentTransitionMatrixTest {

    private static final OrderState PAY_FAILED_STATE = OrderState.PAY_FAILED;
    private static final OrderEvent PAY_FAILED_EVENT = OrderEvent.PAY_FAILED;

    private final FsmEngine engine = new FsmEngine(new OrderTransitionTable().build());

    @Test
    void rule1_paySuccessMatchingAmountMovesToPaid() {
        var decision = engine.decide(PAYING, PAY_SUCCESS, ctx().amountMatch(true).build());
        assertThat(decision.outcome()).isEqualTo(MOVE);
        assertThat(decision.target()).isEqualTo(PAID);
        assertThat(decision.actions()).contains(ALLOCATE_PAID_AMOUNT, CONSUME_INVENTORY);
        assertThat(decision.kind()).isEqualTo(ACCEPT);
        assertThatThrownBy(() -> decision.actions().add(AUDIT))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void rule2_paySuccessMismatchFreezes() {
        var decision = engine.decide(PAYING, PAY_SUCCESS, ctx().amountMatch(false).build());
        assertThat(decision.outcome()).isEqualTo(MOVE);
        assertThat(decision.target()).isEqualTo(AMOUNT_MISMATCH);
        assertThat(decision.actions()).contains(RAISE_ALERT);
    }

    @Test
    void rule3a_duplicateSuccessWithSameTxIdIsIdempotent() {
        var decision = engine.decide(PAID, PAY_SUCCESS, ctx().build());
        assertThat(decision.outcome()).isEqualTo(SAME_STATE);
        assertThat(decision.kind()).isEqualTo(IDEMPOTENT);
        assertThat(decision.target()).isEqualTo(PAID);
        assertThat(decision.actions()).contains(AUDIT);
    }

    @Test
    void rule3b_duplicateSuccessWithDifferentTxIdRaisesDuplicateAlert() {
        var decision = engine.decide(PAID, PAY_SUCCESS, ctx().channelTxId("tx-2").build());
        assertThat(decision.outcome()).isEqualTo(SAME_STATE);
        assertThat(decision.kind()).isEqualTo(DUPLICATE_PAYMENT_ALERT);
        assertThat(decision.target()).isEqualTo(PAID);
        assertThat(decision.actions()).contains(RAISE_ALERT);
    }

    @Test
    void rule4a_failureStaysFailedAndReleasesInventory() {
        var decision = engine.decide(PAYING, PAY_FAILED_EVENT, ctx().build());
        assertThat(decision.outcome()).isEqualTo(MOVE);
        assertThat(decision.target()).isEqualTo(PAY_FAILED_STATE);
        assertThat(decision.actions()).contains(RELEASE_INVENTORY, ENQUEUE_CLOSE_ORDER);
    }

    @Test
    void rule4b_retryInsideWindowReturnsToPaying() {
        var decision = engine.decide(
                PAY_FAILED_STATE,
                RETRY_PAYMENT,
                ctx().retryCount(1).maxRetryCount(3).timeoutElapsed(false).build());
        assertThat(decision.outcome()).isEqualTo(MOVE);
        assertThat(decision.target()).isEqualTo(PAYING);
    }

    @Test
    void rule4b_retryOutsideWindowIsRejectedByTheGuard() {
        var decision = engine.decide(
                PAY_FAILED_STATE, RETRY_PAYMENT, ctx().timeoutElapsed(true).build());
        assertThat(decision.outcome()).isEqualTo(REJECT);
        assertThat(decision.reason()).isEqualTo(FsmEngine.NO_MATCHING_GUARD);
    }

    @Test
    void rule4c_expireAfterRetryWindowReleasesInventory() {
        var decision = engine.decide(
                PAY_FAILED_STATE,
                EXPIRE,
                ctx().timeoutElapsed(true).observation(UNPAID).build());
        assertThat(decision.outcome()).isEqualTo(MOVE);
        assertThat(decision.target()).isEqualTo(EXPIRED);
        assertThat(decision.actions()).contains(RELEASE_INVENTORY);
    }

    @Test
    void rule5a_manualCancelWithConfirmedUnpaidCloses() {
        var decision = engine.decide(
                PAYING, MANUAL_CANCEL, ctx().observation(UNPAID).build());
        assertThat(decision.outcome()).isEqualTo(MOVE);
        assertThat(decision.target()).isEqualTo(CLOSED);
        assertThat(decision.actions()).contains(RELEASE_INVENTORY);
    }

    @Test
    void rule5b_manualCancelWithConfirmedPaidMatchMovesToPaid() {
        var decision = engine.decide(
                PAYING, MANUAL_CANCEL,
                ctx().observation(ObservationStatus.PAID).amountMatch(true).build());
        assertThat(decision.outcome()).isEqualTo(MOVE);
        assertThat(decision.target()).isEqualTo(PAID);
        assertThat(decision.actions()).contains(ALLOCATE_PAID_AMOUNT, CONSUME_INVENTORY);
    }

    @Test
    void rule5c_manualCancelWithConfirmedPaidMismatchFreezes() {
        var decision = engine.decide(
                PAYING, MANUAL_CANCEL,
                ctx().observation(ObservationStatus.PAID).amountMatch(false).build());
        assertThat(decision.outcome()).isEqualTo(MOVE);
        assertThat(decision.target()).isEqualTo(AMOUNT_MISMATCH);
        assertThat(decision.actions()).contains(RAISE_ALERT);
    }

    @Test
    void rule5d_manualCancelWhileGatewayUnreachableIsRetryable() {
        for (var from : List.of(PAYING, PAY_FAILED_STATE)) {
            var decision = engine.decide(
                    from, MANUAL_CANCEL, ctx().observation(UNREACHABLE).build());
            assertThat(decision.outcome()).isEqualTo(SAME_STATE);
            assertThat(decision.kind()).isEqualTo(RETRYABLE);
            assertThat(decision.target()).isEqualTo(from);
        }
    }

    @Test
    void rule6a_expireWithConfirmedUnpaidExpires() {
        var decision = engine.decide(
                PAYING, EXPIRE, ctx().timeoutElapsed(true).observation(UNPAID).build());
        assertThat(decision.outcome()).isEqualTo(MOVE);
        assertThat(decision.target()).isEqualTo(EXPIRED);
        assertThat(decision.actions()).contains(RELEASE_INVENTORY);
    }

    @Test
    void rule6b_expireWithUnreachableGatewayNeedsQuery() {
        var decision = engine.decide(
                PAYING, EXPIRE, ctx().timeoutElapsed(true).observation(UNREACHABLE).build());
        assertThat(decision.outcome()).isEqualTo(MOVE);
        assertThat(decision.target()).isEqualTo(EXPIRED);
        assertThat(decision.kind()).isEqualTo(NEEDS_QUERY);
        assertThat(decision.actions()).contains(RELEASE_INVENTORY, ENQUEUE_STATUS_CHECK);
    }

    @Test
    void rule6_expireWithNullObservationSchedulesReconciliation() {
        var decision = engine.decide(PAYING, EXPIRE, ctx().timeoutElapsed(true).build());
        assertThat(decision.outcome()).isEqualTo(MOVE);
        assertThat(decision.target()).isEqualTo(EXPIRED);
        assertThat(decision.kind()).isEqualTo(NEEDS_QUERY);
        assertThat(decision.actions()).contains(RELEASE_INVENTORY, ENQUEUE_STATUS_CHECK);
    }

    @Test
    void rule6c_expireWithConfirmedPaidMatchMovesToPaid() {
        var decision = engine.decide(
                PAYING, EXPIRE,
                ctx().timeoutElapsed(true)
                        .observation(ObservationStatus.PAID)
                        .amountMatch(true).build());
        assertThat(decision.outcome()).isEqualTo(MOVE);
        assertThat(decision.target()).isEqualTo(PAID);
        assertThat(decision.actions()).contains(ALLOCATE_PAID_AMOUNT, CONSUME_INVENTORY);
    }

    @Test
    void rule6d_expireWithConfirmedPaidMismatchFreezes() {
        var decision = engine.decide(
                PAYING, EXPIRE,
                ctx().timeoutElapsed(true)
                        .observation(ObservationStatus.PAID)
                        .amountMatch(false).build());
        assertThat(decision.outcome()).isEqualTo(MOVE);
        assertThat(decision.target()).isEqualTo(AMOUNT_MISMATCH);
        assertThat(decision.actions()).contains(RAISE_ALERT);
    }

    @Test
    void rule6_expireBeforeTimeoutIsRejectedByTheGuard() {
        var decision = engine.decide(
                PAYING, EXPIRE, ctx().timeoutElapsed(false).observation(UNPAID).build());
        assertThat(decision.outcome()).isEqualTo(REJECT);
        assertThat(decision.reason()).isEqualTo(FsmEngine.NO_MATCHING_GUARD);
    }

    @Test
    void rule7_forceCloseWithManagerOverrideReleasesAndQueuesStatusCheck() {
        var decision = engine.decide(
                PAYING, FORCE_CLOSE, ctx().managerOverrideValid(true).build());
        assertThat(decision.outcome()).isEqualTo(MOVE);
        assertThat(decision.target()).isEqualTo(FORCE_CLOSED);
        assertThat(decision.actions()).contains(RELEASE_INVENTORY, ENQUEUE_STATUS_CHECK);
    }

    @Test
    void rule7_forceCloseWithoutManagerOverrideIsRejected() {
        var decision = engine.decide(
                PAYING, FORCE_CLOSE, ctx().managerOverrideValid(false).build());
        assertThat(decision.outcome()).isEqualTo(REJECT);
        assertThat(decision.reason()).isEqualTo(FsmEngine.NO_MATCHING_GUARD);
    }

    @Test
    void rule8a_forceCloseAfterPaymentIsRejected() {
        for (var from : List.of(
                PAID, REFUNDING, PARTIAL_REFUNDED, FULL_REFUNDED, AMOUNT_MISMATCH)) {
            var decision = engine.decide(from, FORCE_CLOSE, ctx().build());
            assertThat(decision.outcome()).isEqualTo(REJECT);
            assertThat(decision.target()).isEqualTo(from);
        }
    }

    @Test
    void rule8b_payFailedAfterPaidKeepsStateAndRaisesAnomaly() {
        for (var from : List.of(PAID, REFUNDING, PARTIAL_REFUNDED, FULL_REFUNDED)) {
            var decision = engine.decide(from, PAY_FAILED_EVENT, ctx().build());
            assertThat(decision.outcome()).isEqualTo(SAME_STATE);
            assertThat(decision.kind()).isEqualTo(ANOMALY_ALERT);
            assertThat(decision.target()).isEqualTo(from);
            assertThat(decision.actions()).contains(RAISE_ALERT);
        }
    }

    @Test
    void rule9_duplicatePayFailedIsIdempotent() {
        for (var from : List.of(
                PAY_FAILED_STATE, CLOSED, EXPIRED, FORCE_CLOSED, REFUND_MANUAL_REQUIRED)) {
            var decision = engine.decide(from, PAY_FAILED_EVENT, ctx().build());
            assertThat(decision.outcome()).isEqualTo(SAME_STATE);
            assertThat(decision.kind()).isEqualTo(IDEMPOTENT);
            assertThat(decision.target()).isEqualTo(from);
            assertThat(decision.actions()).containsOnly(AUDIT);
        }
    }

    @Test
    void rule10_latePaymentOnExpiredBecomesAbnormalRefund() {
        var decision = engine.decide(EXPIRED, PAY_SUCCESS, ctx().build());
        assertThat(decision.outcome()).isEqualTo(MOVE);
        assertThat(decision.target()).isEqualTo(ABNORMAL_REFUNDING);
        assertThat(decision.actions()).contains(ENQUEUE_REFUND, RELEASE_INVENTORY);
    }

    @Test
    void rule10_latePaymentOnEveryTerminalPaymentStateBecomesAbnormalRefund() {
        for (var from : List.of(CLOSED, EXPIRED, PAY_FAILED_STATE, FORCE_CLOSED)) {
            var decision = engine.decide(from, PAY_SUCCESS, ctx().build());
            assertThat(decision.outcome()).isEqualTo(MOVE);
            assertThat(decision.target()).isEqualTo(ABNORMAL_REFUNDING);
            assertThat(decision.actions()).contains(ENQUEUE_REFUND, RELEASE_INVENTORY);
        }
    }

    @Test
    void rule11_resolveMismatchWithApprovalStartsAbnormalRefund() {
        var decision = engine.decide(
                AMOUNT_MISMATCH, RESOLVE_MISMATCH, ctx().approvalValid(true).build());
        assertThat(decision.outcome()).isEqualTo(MOVE);
        assertThat(decision.target()).isEqualTo(ABNORMAL_REFUNDING);
        assertThat(decision.actions()).contains(ENQUEUE_REFUND, RELEASE_INVENTORY);
    }

    @Test
    void rule11_resolveMismatchWithoutApprovalIsRejected() {
        var decision = engine.decide(
                AMOUNT_MISMATCH, RESOLVE_MISMATCH, ctx().approvalValid(false).build());
        assertThat(decision.outcome()).isEqualTo(REJECT);
        assertThat(decision.reason()).isEqualTo(FsmEngine.NO_MATCHING_GUARD);
    }

    @Test
    void duplicateSuccessIsAbsorbedOnEveryAlreadyRecordedState() {
        for (var from : List.of(
                PAID,
                AMOUNT_MISMATCH,
                ABNORMAL_REFUNDING,
                REFUNDING,
                PARTIAL_REFUNDED,
                FULL_REFUNDED,
                REFUND_MANUAL_REQUIRED)) {
            var decision = engine.decide(from, PAY_SUCCESS, ctx().build());
            assertThat(decision.outcome()).isEqualTo(SAME_STATE);
            assertThat(decision.target()).isEqualTo(from);
            assertThat(decision.actions()).contains(AUDIT);
        }
    }

    @Test
    void undefinedStateEventPairIsRejectedAsUnsupported() {
        var decision = engine.decide(PAID, RESOLVE_MISMATCH, ctx().build());
        assertThat(decision.outcome()).isEqualTo(REJECT);
        assertThat(decision.reason()).isEqualTo(FsmEngine.UNSUPPORTED);
        assertThat(decision.target()).isEqualTo(PAID);
        assertThat(decision.actions()).isEmpty();
    }
}
