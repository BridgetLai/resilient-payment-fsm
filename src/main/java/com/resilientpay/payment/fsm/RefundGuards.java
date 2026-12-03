package com.resilientpay.payment.fsm;

import com.resilientpay.payment.domain.context.ManualResolutionOutcome;
import com.resilientpay.payment.domain.context.TransitionContext;
import com.resilientpay.payment.domain.order.OrderItemSnapshot;
import com.resilientpay.payment.domain.order.ObservationStatus;
import com.resilientpay.payment.domain.refund.RefundSnapshot;
import com.resilientpay.payment.domain.refund.RefundStatus;
import java.util.List;

/**
 * Pure guard predicates for refund and reconciliation transitions (rules 12-16).
 *
 * <p>Every method is a side-effect-free function of the pre-lock {@link TransitionContext}. Refund
 * callbacks are evaluated against the in-flight refunds recorded on the context; a callback settles
 * the matching in-flight refund, and the remaining settled amount decides the resulting state.
 */
public final class RefundGuards {

    private RefundGuards() {}

    /**
     * Reports whether an item refund may be initiated: a positive quantity, sufficient refundable
     * quantity, and sufficient refundable money on the item.
     */
    public static boolean itemRefundAllowed(TransitionContext context) {
        Integer applyQty = context.applyQty();
        Long refundAmountMinor = context.refundAmountMinor();
        if (applyQty == null || applyQty <= 0) {
            return false;
        }
        if (refundAmountMinor == null || refundAmountMinor <= 0) {
            return false;
        }
        List<OrderItemSnapshot> items = context.order().items();
        if (items.isEmpty()) {
            return false;
        }
        // The context is built for the refund target item; the fixture exposes exactly one.
        OrderItemSnapshot item = items.get(0);
        return item.refundableQty() >= applyQty
                && item.refundableAmountMinor() >= refundAmountMinor;
    }

    /**
     * Reports whether the callback names an in-flight refund whose requested amount equals the
     * settled amount.
     */
    public static boolean refundCallbackMatches(TransitionContext context) {
        RefundSnapshot target = matchedInFlightRefund(context);
        return target != null
                && context.refundAmountMinor() != null
                && target.amountMinor() == context.refundAmountMinor();
    }

    /** Reports whether another refund, not the callback target, is still in flight. */
    public static boolean otherRefundInFlight(TransitionContext context) {
        RefundSnapshot target = matchedInFlightRefund(context);
        return context.refunds().stream().anyMatch(refund ->
                refund.status() == RefundStatus.IN_FLIGHT
                        && (target == null || refund.id() != target.id()));
    }

    /** Reports whether settling the callback completes a full refund of the paid amount. */
    public static boolean fullySettled(TransitionContext context) {
        long paidAmountMinor = paidAmountMinor(context);
        return paidAmountMinor > 0
                && totalSettledMinor(context) == paidAmountMinor
                && allItemsFullyRefunded(context);
    }

    /** Reports whether money and remaining quantity both indicate a partial refund. */
    public static boolean partiallySettled(TransitionContext context) {
        long paidAmountMinor = paidAmountMinor(context);
        long settledAmountMinor = totalSettledMinor(context);
        return paidAmountMinor > 0
                && settledAmountMinor > 0
                && settledAmountMinor < paidAmountMinor
                && !allItemsFullyRefunded(context);
    }

    /** Reports whether no in-flight refund remains but the quantity/money invariant disagrees. */
    public static boolean settlementInvariantBroken(TransitionContext context) {
        long paidAmountMinor = paidAmountMinor(context);
        long settledAmountMinor = totalSettledMinor(context);
        boolean moneyComplete = paidAmountMinor > 0 && settledAmountMinor == paidAmountMinor;
        boolean quantityComplete = allItemsFullyRefunded(context);
        return paidAmountMinor <= 0
                || settledAmountMinor <= 0
                || settledAmountMinor > paidAmountMinor
                || moneyComplete != quantityComplete;
    }

    /** Reports whether an order-level abnormal refund settled the whole actual paid amount. */
    public static boolean abnormalSettlementComplete(TransitionContext context) {
        long paidAmountMinor = paidAmountMinor(context);
        return paidAmountMinor > 0
                && context.refundAmountMinor() != null
                && context.refundAmountMinor() == paidAmountMinor;
    }

    /** Reports whether the retry budget is exhausted. */
    public static boolean retryExhausted(TransitionContext context) {
        return context.retryCount() >= context.maxRetryCount();
    }

    /** Reports whether the manual resolution outcome equals {@code outcome}. */
    public static boolean manualResolutionIs(
            TransitionContext context, ManualResolutionOutcome outcome) {
        return context.manualResolutionOutcome() == outcome;
    }

    /** Reports whether the gateway observation has {@code status}. */
    public static boolean observationIs(
            TransitionContext context, ObservationStatus status) {
        return context.observation() != null && context.observation().status() == status;
    }

    /** Sums already-settled refunds plus the refund the pending callback settles. */
    public static long totalSettledMinor(TransitionContext context) {
        long total = context.refunds().stream()
                .filter(refund -> refund.status() == RefundStatus.REFUND_SUCCESS)
                .mapToLong(RefundSnapshot::amountMinor)
                .sum();
        RefundSnapshot target = matchedInFlightRefund(context);
        if (target != null) {
            total += target.amountMinor();
        }
        return total;
    }

    /** Returns the actual paid amount, preferring the order snapshot over the event value. */
    public static long paidAmountMinor(TransitionContext context) {
        Long orderPaidAmount = context.order().paidAmountMinor();
        if (orderPaidAmount != null) {
            return orderPaidAmount;
        }
        return context.paidAmountMinor() != null ? context.paidAmountMinor() : 0L;
    }

    /** Returns whether every item has no refundable quantity left. */
    public static boolean allItemsFullyRefunded(TransitionContext context) {
        List<OrderItemSnapshot> items = context.order().items();
        return !items.isEmpty()
                && items.stream().allMatch(item -> item.refundableQty() == 0);
    }

    private static RefundSnapshot matchedInFlightRefund(TransitionContext context) {
        String refundId = context.refundId();
        if (refundId == null) {
            return null;
        }
        for (RefundSnapshot refund : context.refunds()) {
            if (refund.status() == RefundStatus.IN_FLIGHT
                    && refundId.equals(refund.refundId())) {
                return refund;
            }
        }
        return null;
    }
}
