package com.resilientpay.payment.outbox;

/** Outcome of one attempt to deliver an outbox task. */
public enum OutboxDeliveryOutcome {
    /** The task was delivered and may be marked sent. */
    DELIVERED,
    /** A transient failure; the row stays pending and backs off. */
    RETRYABLE,
    /** A definitive failure; the row must be dead-lettered. */
    DEAD_LETTER
}
