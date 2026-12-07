package com.resilientpay.payment.domain.refund;

/** Normalized retry classification for a refund callback failure. */
public enum RefundFailureKind {
    /** The failure may succeed on retry; keep the refund in flight and back off. */
    RETRYABLE,
    /** The failure is definitive; hand the refund to manual resolution. */
    NON_RETRYABLE
}
