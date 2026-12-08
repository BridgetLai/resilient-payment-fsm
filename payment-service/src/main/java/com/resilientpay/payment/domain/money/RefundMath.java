package com.resilientpay.payment.domain.money;

import com.resilientpay.payment.domain.order.OrderItemSnapshot;
import java.util.Objects;

/**
 * Computes the exact amount to refund for a requested quantity of an order item.
 *
 * <p>The calculation uses only the item's remaining refundable quantity and amount in {@code long}
 * minor units. Partial quantities receive their floored pro-rata share; refunding the full
 * refundable quantity always returns the whole remaining amount. Successive refunds therefore sum
 * to the original refundable amount without loss or over-refund.
 *
 * <p>This class is framework-free and side-effect-free.
 */
public final class RefundMath {

    private RefundMath() {}

    /**
     * Returns the amount to refund for {@code qty} units of {@code item}.
     *
     * @param item item snapshot holding the remaining refundable quantity and amount
     * @param qty quantity to refund, greater than zero and no greater than the refundable quantity
     * @return refund amount in minor currency units, never negative
     * @throws IllegalArgumentException if the quantity is non-positive, exceeds the item's
     *     refundable quantity, or the item's refundable amount is negative
     * @throws ArithmeticException if the intermediate product overflows a {@code long}
     */
    public static long refundAmountForQty(OrderItemSnapshot item, int qty) {
        Objects.requireNonNull(item, "item");
        if (qty <= 0) {
            throw new IllegalArgumentException("qty must be positive: " + qty);
        }
        if (qty > item.refundableQty()) {
            throw new IllegalArgumentException(
                    "qty exceeds refundable quantity: " + qty + " > " + item.refundableQty());
        }
        long refundableAmountMinor = item.refundableAmountMinor();
        if (refundableAmountMinor < 0) {
            throw new IllegalArgumentException(
                    "refundableAmountMinor must not be negative: " + refundableAmountMinor);
        }
        if (qty == item.refundableQty()) {
            return refundableAmountMinor;
        }
        return Math.multiplyExact(refundableAmountMinor, (long) qty) / item.refundableQty();
    }
}
