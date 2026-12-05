package com.resilientpay.payment.service;

/** Result of one audit outbox relay attempt. */
public enum AuditRelayOutcome {
    /** The audit row was inserted and the outbox row was marked sent. */
    SENT,
    /** The row was already materialised or already sent. */
    ALREADY_SENT,
    /** No outbox row exists for the requested id. */
    NOT_FOUND,
    /** A transient failure left the row pending for a later retry. */
    RETRY_SCHEDULED,
    /** The row cannot be materialised and was moved to the dead-letter state. */
    DEAD_LETTER
}
