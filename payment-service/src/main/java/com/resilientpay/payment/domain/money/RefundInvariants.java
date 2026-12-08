package com.resilientpay.payment.domain.money;

import com.resilientpay.payment.domain.order.OrderItemSnapshot;
import com.resilientpay.payment.domain.refund.RefundSnapshot;
import com.resilientpay.payment.domain.refund.RefundStatus;
import java.util.List;
import java.util.Objects;

/**
 * Pure predicates describing when an order has been fully refunded.
 *
 * <p>Full refund is an invariant over three facts: no refund is still in flight, the settled
 * refunds add up to exactly the paid amount, and no item retains refundable quantity. Only
 * successful refunds count as settled; rejected and written-off refunds do not.
 *
 * <p>This class is framework-free and side-effect-free.
 */
public final class RefundInvariants {

    private RefundInvariants() {}

    /**
     * Reports whether the order is fully refunded.
     *
     * @param paidAmountMinor actual amount paid in minor currency units
     * @param refunds refunds recorded for the order; any in-flight refund makes the result false
     * @param items order items, each of which must have zero refundable quantity
     * @return {@code true} when there is no in-flight refund, the settled total equals the paid
     *     amount, and every item has {@code refundableQty == 0}
     * @throws ArithmeticException if summing settled refunds overflows a {@code long}
     */
    public static boolean isFullyRefunded(
            long paidAmountMinor,
            List<RefundSnapshot> refunds,
            List<OrderItemSnapshot> items) {
        Objects.requireNonNull(refunds, "refunds");
        Objects.requireNonNull(items, "items");

        long settledMinor = 0;
        for (RefundSnapshot refund : refunds) {
            Objects.requireNonNull(refund, "refund");
            if (refund.status() == RefundStatus.IN_FLIGHT) {
                return false;
            }
            if (refund.status() == RefundStatus.REFUND_SUCCESS) {
                settledMinor = Math.addExact(settledMinor, refund.amountMinor());
            }
        }
        if (settledMinor != paidAmountMinor) {
            return false;
        }

        for (OrderItemSnapshot item : items) {
            Objects.requireNonNull(item, "item");
            if (item.refundableQty() != 0) {
                return false;
            }
        }
        return true;
    }
}
