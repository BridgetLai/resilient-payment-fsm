package com.resilientpay.payment.domain.refund;

/**
 * Immutable snapshot of a refund at the time a transition is evaluated.
 *
 * @param id refund identifier
 * @param refundId gateway idempotency key for the refund
 * @param orderId parent order identifier
 * @param itemId refunded item, or {@code null} for order-level abnormal refunds
 * @param amountMinor requested refund amount in minor currency units
 * @param refundedQty quantity refunded, zero for order-level refunds
 * @param status current refund status
 * @param failureCode last gateway failure code, or {@code null}
 * @param version optimistic locking version
 */
public record RefundSnapshot(
        long id,
        String refundId,
        long orderId,
        Long itemId,
        long amountMinor,
        int refundedQty,
        RefundStatus status,
        String failureCode,
        long version) {}
