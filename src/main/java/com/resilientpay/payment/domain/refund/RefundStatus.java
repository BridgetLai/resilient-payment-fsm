package com.resilientpay.payment.domain.refund;

/**
 * Lifecycle status of an individual refund.
 *
 * <p>{@link #IN_FLIGHT} covers refunds that are queued, sent, or awaiting a gateway retry. The
 * terminal statuses are {@link #REFUND_SUCCESS}, {@link #REFUND_REJECTED}, and
 * {@link #WRITTEN_OFF}.
 */
public enum RefundStatus {
    IN_FLIGHT,
    REFUND_SUCCESS,
    REFUND_REJECTED,
    WRITTEN_OFF
}
