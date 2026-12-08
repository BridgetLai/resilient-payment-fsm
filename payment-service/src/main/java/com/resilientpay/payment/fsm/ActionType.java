package com.resilientpay.payment.fsm;

/**
 * Side effects a caller must apply after a transition decision.
 *
 * <p>The FSM only names actions; it never performs I/O. Later layers translate every action into
 * persistence, outbox, cache, or alert work inside the order transaction.
 */
public enum ActionType {
    /** Persist the actual paid amount and allocate it across order items pro-rata. */
    ALLOCATE_PAID_AMOUNT,
    /** Consume the inventory reserved for the order. */
    CONSUME_INVENTORY,
    /** Release the inventory reserved for the order. */
    RELEASE_INVENTORY,
    /** Enqueue an outbox refund task. */
    ENQUEUE_REFUND,
    /** Record a refund settlement received while manual handling is frozen. */
    RECORD_REFUND_SETTLEMENT,
    /** Record a gateway refund failure code and, when terminal, mark the refund rejected. */
    RECORD_REFUND_FAILURE,
    /** Enqueue an outbox gateway status-check task. */
    ENQUEUE_STATUS_CHECK,
    /** Enqueue the asynchronous system cleanup close of the gateway order. */
    ENQUEUE_CLOSE_ORDER,
    /** Clear the order's reconciliation flag after a confirmed closed/unpaid observation. */
    CLEAR_RECONCILE,
    /** Set the order's reconciliation flag so a reconciliation worker picks it up. */
    SET_RECONCILE,
    /** Raise an operations alert. */
    RAISE_ALERT,
    /** Refresh the Redis read cache for the order. */
    REFRESH_READ_CACHE,
    /** Write an audit entry. */
    AUDIT
}
