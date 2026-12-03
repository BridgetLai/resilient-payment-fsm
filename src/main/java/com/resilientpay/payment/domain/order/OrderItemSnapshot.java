package com.resilientpay.payment.domain.order;

/**
 * Immutable snapshot of an order item at the time a transition is evaluated.
 *
 * @param id item identifier
 * @param sku stock keeping unit
 * @param qty quantity ordered
 * @param unitPriceMinor unit price in minor currency units
 * @param refundableQty quantity still available for refund
 * @param refundableAmountMinor amount still available for refund in minor currency units
 * @param version optimistic locking version
 */
public record OrderItemSnapshot(
        long id,
        String sku,
        int qty,
        long unitPriceMinor,
        int refundableQty,
        long refundableAmountMinor,
        long version) {}
