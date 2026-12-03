package com.resilientpay.payment.fsm;

/** Semantic classification of a transition, used by callers to choose side effects. */
public enum TransitionKind {
    /** A normal accepted transition. */
    ACCEPT,
    /** The event repeats a fact the state already reflects; no transition work is needed. */
    IDEMPOTENT,
    /** A contradictory event that keeps the current state and raises a high-priority alert. */
    ANOMALY_ALERT,
    /** The event cannot be processed yet; the caller may retry after a transient failure. */
    RETRYABLE,
    /** A duplicate payment arrived on an already paid order and needs manual refunding. */
    DUPLICATE_PAYMENT_ALERT,
    /** The state changed but the gateway result is unknown, so reconciliation must follow. */
    NEEDS_QUERY
}
