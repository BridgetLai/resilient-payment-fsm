package com.resilientpay.payment.domain.order;

/** Lifecycle states of a payment order. */
public enum OrderState {
    PAYING,
    PAID,
    AMOUNT_MISMATCH,
    PAY_FAILED,
    CLOSED,
    EXPIRED,
    FORCE_CLOSED,
    ABNORMAL_REFUNDING,
    REFUNDING,
    PARTIAL_REFUNDED,
    FULL_REFUNDED,
    REFUND_MANUAL_REQUIRED
}
