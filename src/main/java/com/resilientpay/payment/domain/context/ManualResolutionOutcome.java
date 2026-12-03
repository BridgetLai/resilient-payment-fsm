package com.resilientpay.payment.domain.context;

/** Operator outcome for resolving an order stuck in {@code REFUND_MANUAL_REQUIRED}. */
public enum ManualResolutionOutcome {
    REFUND_COMPLETED,
    WRITTEN_OFF
}
