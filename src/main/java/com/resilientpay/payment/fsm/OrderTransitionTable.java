package com.resilientpay.payment.fsm;

import static com.resilientpay.payment.fsm.ActionType.ALLOCATE_PAID_AMOUNT;
import static com.resilientpay.payment.fsm.ActionType.AUDIT;
import static com.resilientpay.payment.fsm.ActionType.CONSUME_INVENTORY;
import static com.resilientpay.payment.fsm.ActionType.ENQUEUE_CLOSE_ORDER;
import static com.resilientpay.payment.fsm.ActionType.ENQUEUE_REFUND;
import static com.resilientpay.payment.fsm.ActionType.ENQUEUE_STATUS_CHECK;
import static com.resilientpay.payment.fsm.ActionType.RAISE_ALERT;
import static com.resilientpay.payment.fsm.ActionType.REFRESH_READ_CACHE;
import static com.resilientpay.payment.fsm.ActionType.RELEASE_INVENTORY;
import static com.resilientpay.payment.fsm.TransitionKind.ACCEPT;
import static com.resilientpay.payment.fsm.TransitionKind.ANOMALY_ALERT;
import static com.resilientpay.payment.fsm.TransitionKind.DUPLICATE_PAYMENT_ALERT;
import static com.resilientpay.payment.fsm.TransitionKind.IDEMPOTENT;
import static com.resilientpay.payment.fsm.TransitionKind.NEEDS_QUERY;
import static com.resilientpay.payment.fsm.TransitionKind.RETRYABLE;
import static com.resilientpay.payment.fsm.TransitionOutcome.MOVE;
import static com.resilientpay.payment.fsm.TransitionOutcome.SAME_STATE;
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

import com.resilientpay.payment.domain.context.TransitionContext;
import com.resilientpay.payment.domain.order.GatewayObservation;
import com.resilientpay.payment.domain.order.ObservationStatus;
import com.resilientpay.payment.domain.order.OrderEvent;
import com.resilientpay.payment.domain.order.OrderState;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Builds the order transition table for rules 1-11 of {@code docs/spec.md}.
 *
 * <p>Refund and reconciliation rows (rules 12-16) are added by a later table extension. Guards are
 * pure predicates, evaluated in registration order.
 */
public final class OrderTransitionTable {

    private static final Set<ActionType> EMPTY_ACTIONS = Set.of();
    private static final Set<ActionType> AUDIT_ONLY = Set.of(AUDIT);
    private static final Set<ActionType> PAID_ACTIONS =
            Set.of(ALLOCATE_PAID_AMOUNT, CONSUME_INVENTORY, REFRESH_READ_CACHE, AUDIT);
    private static final Set<ActionType> MISMATCH_ACTIONS = Set.of(RAISE_ALERT, AUDIT);
    private static final Set<ActionType> FAILED_ACTIONS =
            Set.of(RELEASE_INVENTORY, ENQUEUE_CLOSE_ORDER);
    private static final Set<ActionType> RELEASED_ACTIONS = Set.of(RELEASE_INVENTORY, AUDIT);
    private static final Set<ActionType> UNREACHABLE_ACTIONS =
            Set.of(RELEASE_INVENTORY, ENQUEUE_STATUS_CHECK, AUDIT);
    private static final Set<ActionType> FORCE_CLOSE_ACTIONS =
            Set.of(RELEASE_INVENTORY, ENQUEUE_STATUS_CHECK, AUDIT);
    private static final Set<ActionType> ABNORMAL_REFUND_ACTIONS =
            Set.of(ENQUEUE_REFUND, RELEASE_INVENTORY, AUDIT);
    private static final Set<ActionType> ANOMALY_ACTIONS = Set.of(RAISE_ALERT, AUDIT);
    private static final Set<ActionType> DUPLICATE_PAYMENT_ACTIONS = Set.of(RAISE_ALERT, AUDIT);

    private static final Predicate<TransitionContext> ALWAYS = context -> true;
    private static final Predicate<TransitionContext> AMOUNT_MATCH = TransitionContext::amountMatch;
    private static final Predicate<TransitionContext> OBSERVATION_PAID =
            context -> observationIs(context, ObservationStatus.PAID);
    private static final Predicate<TransitionContext> PAID_AND_MATCH =
            context -> OBSERVATION_PAID.test(context) && context.amountMatch();
    private static final Predicate<TransitionContext> PAID_AND_MISMATCH =
            context -> OBSERVATION_PAID.test(context) && !context.amountMatch();
    private static final Predicate<TransitionContext> CONFIRMED_UNPAID =
            context -> observationIs(context, ObservationStatus.UNPAID)
                    || observationIs(context, ObservationStatus.CLOSED);
    private static final Predicate<TransitionContext> TIMEOUT_ELAPSED =
            TransitionContext::timeoutElapsed;
    private static final Predicate<TransitionContext> TIMEOUT_AND_CONFIRMED_UNPAID =
            context -> context.timeoutElapsed() && CONFIRMED_UNPAID.test(context);
    private static final Predicate<TransitionContext> TIMEOUT_AND_PAID_AND_MATCH =
            context -> context.timeoutElapsed() && PAID_AND_MATCH.test(context);
    private static final Predicate<TransitionContext> TIMEOUT_AND_PAID_AND_MISMATCH =
            context -> context.timeoutElapsed() && PAID_AND_MISMATCH.test(context);
    private static final Predicate<TransitionContext> CAN_RETRY =
            context -> !context.timeoutElapsed()
                    && context.retryCount() < context.maxRetryCount();
    private static final Predicate<TransitionContext> MANAGER_OVERRIDE =
            TransitionContext::managerOverrideValid;
    private static final Predicate<TransitionContext> APPROVAL_RECORDED =
            TransitionContext::approvalValid;
    private static final Predicate<TransitionContext> DIFFERENT_CHANNEL_TX_ID =
            context -> context.channelTxId() != null
                    && !context.channelTxId().equals(context.order().channelTxId());

    private static final OrderState PAY_FAILED_STATE = OrderState.PAY_FAILED;
    private static final OrderEvent PAY_FAILED_EVENT = OrderEvent.PAY_FAILED;

    private static final String R1_PAID = "PAY_SUCCESS_AMOUNT_MATCH";
    private static final String R2_MISMATCH = "PAY_SUCCESS_AMOUNT_MISMATCH";
    private static final String R3_DUPLICATE = "DUPLICATE_PAY_SUCCESS_SAME_TXID";
    private static final String R3_DUPLICATE_PAYMENT = "DUPLICATE_PAY_SUCCESS_DIFFERENT_TXID";
    private static final String R4A_FAILED = "PAY_FAILED_RELEASES_INVENTORY_AND_CLOSES";
    private static final String R4B_RETRY = "PAY_FAILED_RETRY_WINDOW_OPEN";
    private static final String R4C_EXPIRED = "RETRY_WINDOW_ELAPSED";
    private static final String R5_CLOSED = "MANUAL_CANCEL_CONFIRMED_UNPAID";
    private static final String R5_PAID = "MANUAL_CANCEL_CONFIRMED_PAID_MATCH";
    private static final String R5_MISMATCH = "MANUAL_CANCEL_CONFIRMED_PAID_MISMATCH";
    private static final String R5_RETRYABLE = "MANUAL_CANCEL_GATEWAY_UNREACHABLE";
    private static final String R6_EXPIRED = "EXPIRE_CONFIRMED_UNPAID";
    private static final String R6_NEEDS_QUERY = "EXPIRE_GATEWAY_UNKNOWN";
    private static final String R6_PAID = "EXPIRE_CONFIRMED_PAID_MATCH";
    private static final String R6_MISMATCH = "EXPIRE_CONFIRMED_PAID_MISMATCH";
    private static final String R7_FORCE_CLOSED = "FORCE_CLOSE_MANAGER_OVERRIDE";
    private static final String R8A_FORCE_CLOSE_REJECTED = "FORCE_CLOSE_REJECTED_AFTER_PAYMENT";
    private static final String R8B_ANOMALY = "PAY_FAILED_ANOMALY_AFTER_PAYMENT";
    private static final String R9_DUPLICATE_FAILED = "DUPLICATE_PAY_FAILED";
    private static final String R10_ABNORMAL_REFUND = "LATE_PAY_SUCCESS_ABNORMAL_REFUND";
    private static final String R11_RESOLVED = "RESOLVE_MISMATCH_APPROVED";

    /**
     * Builds an immutable transition table.
     *
     * @return state to event to ordered transition rows
     */
    public Map<OrderState, Map<OrderEvent, List<Transition>>> build() {
        Map<OrderState, Map<OrderEvent, List<Transition>>> table =
                new EnumMap<>(OrderState.class);
        paymentTransitions(table);
        return freeze(table);
    }

    private static void paymentTransitions(
            Map<OrderState, Map<OrderEvent, List<Transition>>> table) {
        registerPaying(table);
        registerPaid(table);
        registerAmountMismatch(table);
        registerPayFailed(table);
        registerClosed(table);
        registerExpired(table);
        registerForceClosed(table);
        registerAbnormalRefunding(table);
        registerRefundingStates(table);
        registerRefundManualRequired(table);
    }

    private static void registerPaying(
            Map<OrderState, Map<OrderEvent, List<Transition>>> table) {
        // Rule 1 and rule 2: matching payment settles; mismatch freezes for resolution.
        move(table, PAYING, PAY_SUCCESS, AMOUNT_MATCH, PAID, ACCEPT, PAID_ACTIONS, R1_PAID);
        move(table, PAYING, PAY_SUCCESS, ALWAYS, AMOUNT_MISMATCH, ACCEPT, MISMATCH_ACTIONS,
                R2_MISMATCH);

        // Rule 4a: a definitive failure stays PAY_FAILED, releases inventory, and closes the
        // gateway order asynchronously so the basket is never blocked.
        move(table, PAYING, PAY_FAILED_EVENT, ALWAYS, PAY_FAILED_STATE, ACCEPT,
                FAILED_ACTIONS, R4A_FAILED);

        // Rule 5: manual cancellation is decided from a fresh gateway observation.
        registerManualCancel(table, PAYING);
        registerExpire(table, PAYING);

        // Rule 7: break-glass close bypasses the gateway and schedules reconciliation.
        move(table, PAYING, FORCE_CLOSE, MANAGER_OVERRIDE, FORCE_CLOSED, NEEDS_QUERY,
                FORCE_CLOSE_ACTIONS, R7_FORCE_CLOSED);
    }

    private static void registerPaid(
            Map<OrderState, Map<OrderEvent, List<Transition>>> table) {
        // Rule 3: a different channel TxID on a paid order is a duplicate charge.
        same(table, PAID, PAY_SUCCESS, DIFFERENT_CHANNEL_TX_ID, DUPLICATE_PAYMENT_ALERT,
                DUPLICATE_PAYMENT_ACTIONS, R3_DUPLICATE_PAYMENT);
        same(table, PAID, PAY_SUCCESS, ALWAYS, IDEMPOTENT, AUDIT_ONLY, R3_DUPLICATE);

        // Rule 8a: captured money is never released through a close.
        reject(table, PAID, FORCE_CLOSE, R8A_FORCE_CLOSE_REJECTED);

        // Rule 8b: a backward failure after payment is contradictory, so keep state and alert.
        same(table, PAID, PAY_FAILED_EVENT, ALWAYS, ANOMALY_ALERT, ANOMALY_ACTIONS, R8B_ANOMALY);
    }

    private static void registerAmountMismatch(
            Map<OrderState, Map<OrderEvent, List<Transition>>> table) {
        same(table, AMOUNT_MISMATCH, PAY_SUCCESS, ALWAYS, IDEMPOTENT, AUDIT_ONLY, R3_DUPLICATE);
        reject(table, AMOUNT_MISMATCH, FORCE_CLOSE, R8A_FORCE_CLOSE_REJECTED);

        // Rule 11: only a recorded risk/operations approval releases the frozen order.
        move(table, AMOUNT_MISMATCH, RESOLVE_MISMATCH, APPROVAL_RECORDED, ABNORMAL_REFUNDING,
                ACCEPT, ABNORMAL_REFUND_ACTIONS, R11_RESOLVED);
    }

    private static void registerPayFailed(
            Map<OrderState, Map<OrderEvent, List<Transition>>> table) {
        // Rule 4b: retry inside the failure window only. The current gateway profile never emits
        // RETRY_PAYMENT, but the row remains for specification parity.
        move(table, PAY_FAILED_STATE, RETRY_PAYMENT, CAN_RETRY, PAYING, ACCEPT, AUDIT_ONLY,
                R4B_RETRY);

        // Rule 4c: the retry window elapsed, so expire and release inventory. Only a confirmed
        // unpaid observation allows a plain expiry; an unreachable or unknown result must be
        // reconciled with a follow-up status check.
        move(table, PAY_FAILED_STATE, EXPIRE, TIMEOUT_AND_CONFIRMED_UNPAID, EXPIRED, ACCEPT,
                RELEASED_ACTIONS, R4C_EXPIRED);
        move(table, PAY_FAILED_STATE, EXPIRE, TIMEOUT_ELAPSED, EXPIRED, NEEDS_QUERY,
                UNREACHABLE_ACTIONS, R6_NEEDS_QUERY);

        registerManualCancel(table, PAY_FAILED_STATE);

        // Rule 9: repeating the recorded failure is an idempotent no-op.
        same(table, PAY_FAILED_STATE, PAY_FAILED_EVENT, ALWAYS, IDEMPOTENT, AUDIT_ONLY,
                R9_DUPLICATE_FAILED);

        // Rule 10: a payment that arrives after the failure is refunded in full.
        move(table, PAY_FAILED_STATE, PAY_SUCCESS, ALWAYS, ABNORMAL_REFUNDING, ACCEPT,
                ABNORMAL_REFUND_ACTIONS, R10_ABNORMAL_REFUND);
    }

    private static void registerClosed(
            Map<OrderState, Map<OrderEvent, List<Transition>>> table) {
        same(table, CLOSED, PAY_FAILED_EVENT, ALWAYS, IDEMPOTENT, AUDIT_ONLY, R9_DUPLICATE_FAILED);
        move(table, CLOSED, PAY_SUCCESS, ALWAYS, ABNORMAL_REFUNDING, ACCEPT,
                ABNORMAL_REFUND_ACTIONS, R10_ABNORMAL_REFUND);
    }

    private static void registerExpired(
            Map<OrderState, Map<OrderEvent, List<Transition>>> table) {
        same(table, EXPIRED, PAY_FAILED_EVENT, ALWAYS, IDEMPOTENT, AUDIT_ONLY, R9_DUPLICATE_FAILED);
        move(table, EXPIRED, PAY_SUCCESS, ALWAYS, ABNORMAL_REFUNDING, ACCEPT,
                ABNORMAL_REFUND_ACTIONS, R10_ABNORMAL_REFUND);
    }

    private static void registerForceClosed(
            Map<OrderState, Map<OrderEvent, List<Transition>>> table) {
        same(table, FORCE_CLOSED, PAY_FAILED_EVENT, ALWAYS, IDEMPOTENT, AUDIT_ONLY,
                R9_DUPLICATE_FAILED);
        move(table, FORCE_CLOSED, PAY_SUCCESS, ALWAYS, ABNORMAL_REFUNDING, ACCEPT,
                ABNORMAL_REFUND_ACTIONS, R10_ABNORMAL_REFUND);
    }

    private static void registerAbnormalRefunding(
            Map<OrderState, Map<OrderEvent, List<Transition>>> table) {
        same(table, ABNORMAL_REFUNDING, PAY_SUCCESS, ALWAYS, IDEMPOTENT, AUDIT_ONLY,
                R3_DUPLICATE);
    }

    private static void registerRefundingStates(
            Map<OrderState, Map<OrderEvent, List<Transition>>> table) {
        for (OrderState state : List.of(REFUNDING, PARTIAL_REFUNDED, FULL_REFUNDED)) {
            same(table, state, PAY_SUCCESS, ALWAYS, IDEMPOTENT, AUDIT_ONLY, R3_DUPLICATE);
            same(table, state, PAY_FAILED_EVENT, ALWAYS, ANOMALY_ALERT, ANOMALY_ACTIONS,
                    R8B_ANOMALY);
            reject(table, state, FORCE_CLOSE, R8A_FORCE_CLOSE_REJECTED);
        }
    }

    private static void registerRefundManualRequired(
            Map<OrderState, Map<OrderEvent, List<Transition>>> table) {
        same(table, REFUND_MANUAL_REQUIRED, PAY_SUCCESS, ALWAYS, IDEMPOTENT, AUDIT_ONLY,
                R3_DUPLICATE);
        same(table, REFUND_MANUAL_REQUIRED, PAY_FAILED_EVENT, ALWAYS, IDEMPOTENT, AUDIT_ONLY,
                R9_DUPLICATE_FAILED);
    }

    private static void registerManualCancel(
            Map<OrderState, Map<OrderEvent, List<Transition>>> table, OrderState from) {
        move(table, from, MANUAL_CANCEL, PAID_AND_MATCH, PAID, ACCEPT, PAID_ACTIONS, R5_PAID);
        move(table, from, MANUAL_CANCEL, PAID_AND_MISMATCH, AMOUNT_MISMATCH, ACCEPT,
                MISMATCH_ACTIONS, R5_MISMATCH);
        move(table, from, MANUAL_CANCEL, CONFIRMED_UNPAID, CLOSED, ACCEPT, RELEASED_ACTIONS,
                R5_CLOSED);
        same(table, from, MANUAL_CANCEL, ALWAYS, RETRYABLE, AUDIT_ONLY, R5_RETRYABLE);
    }

    private static void registerExpire(
            Map<OrderState, Map<OrderEvent, List<Transition>>> table, OrderState from) {
        move(table, from, EXPIRE, TIMEOUT_AND_PAID_AND_MATCH, PAID, ACCEPT, PAID_ACTIONS,
                R6_PAID);
        move(table, from, EXPIRE, TIMEOUT_AND_PAID_AND_MISMATCH, AMOUNT_MISMATCH, ACCEPT,
                MISMATCH_ACTIONS, R6_MISMATCH);
        // Only a confirmed unpaid observation yields a plain expiry. An unreachable or unknown
        // result may actually be paid, so it must schedule reconciliation instead.
        move(table, from, EXPIRE, TIMEOUT_AND_CONFIRMED_UNPAID, EXPIRED, ACCEPT, RELEASED_ACTIONS,
                R6_EXPIRED);
        move(table, from, EXPIRE, TIMEOUT_ELAPSED, EXPIRED, NEEDS_QUERY, UNREACHABLE_ACTIONS,
                R6_NEEDS_QUERY);
    }

    private static void move(
            Map<OrderState, Map<OrderEvent, List<Transition>>> table,
            OrderState from,
            OrderEvent event,
            Predicate<TransitionContext> guard,
            OrderState target,
            TransitionKind kind,
            Set<ActionType> actions,
            String reason) {
        add(table, from, new Transition(event, guard, MOVE, target, kind, actions, reason));
    }

    private static void same(
            Map<OrderState, Map<OrderEvent, List<Transition>>> table,
            OrderState state,
            OrderEvent event,
            Predicate<TransitionContext> guard,
            TransitionKind kind,
            Set<ActionType> actions,
            String reason) {
        add(table, state, new Transition(event, guard, SAME_STATE, state, kind, actions, reason));
    }

    private static void reject(
            Map<OrderState, Map<OrderEvent, List<Transition>>> table,
            OrderState state,
            OrderEvent event,
            String reason) {
        add(table, state, new Transition(event, ALWAYS, TransitionOutcome.REJECT, state, null,
                EMPTY_ACTIONS, reason));
    }

    private static void add(
            Map<OrderState, Map<OrderEvent, List<Transition>>> table,
            OrderState state,
            Transition transition) {
        table.computeIfAbsent(state, ignored -> new EnumMap<>(OrderEvent.class))
                .computeIfAbsent(transition.event(), ignored -> new ArrayList<>())
                .add(transition);
    }

    private static Map<OrderState, Map<OrderEvent, List<Transition>>> freeze(
            Map<OrderState, Map<OrderEvent, List<Transition>>> table) {
        Map<OrderState, Map<OrderEvent, List<Transition>>> frozen =
                new EnumMap<>(OrderState.class);
        table.forEach((state, byEvent) -> {
            Map<OrderEvent, List<Transition>> frozenEvents = new EnumMap<>(OrderEvent.class);
            byEvent.forEach(
                    (event, rows) -> frozenEvents.put(event, List.copyOf(rows)));
            frozen.put(state, Collections.unmodifiableMap(frozenEvents));
        });
        return Collections.unmodifiableMap(frozen);
    }

    private static boolean observationIs(
            TransitionContext context, ObservationStatus status) {
        GatewayObservation observation = context.observation();
        return observation != null && observation.status() == status;
    }

    /** Creates a table builder. */
    public OrderTransitionTable() {}
}
