package com.resilientpay.payment.domain.order;

/**
 * Events accepted by the order state machine.
 *
 * <p>{@link #RETRY_PAYMENT} exists for specification parity even though the current gateway
 * profile never emits it.
 */
public enum OrderEvent {
    PAY_SUCCESS,
    PAY_FAILED,
    RETRY_PAYMENT,
    MANUAL_CANCEL,
    EXPIRE,
    FORCE_CLOSE,
    RESOLVE_MISMATCH,
    APPLY_ITEM_REFUND,
    REFUND_CALLBACK_SUCCESS,
    REFUND_CALLBACK_FAILED,
    REFUND_REJECTED,
    REFUND_FAILED_EXHAUSTED,
    MANUAL_REFUND_RESOLVED,
    STATUS_CHECK,
    RECONCILE_CONFIRMED_UNPAID,
    /** An external refund was confirmed by reconciliation and needs manual settlement. */
    RECONCILE_EXTERNAL_REFUND
}
