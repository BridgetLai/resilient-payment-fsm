package com.resilientpay.payment.fsm;

/** Outcome shape of a transition decision. */
public enum TransitionOutcome {
    /** Move the order to the decision's target state. */
    MOVE,
    /** Keep the current state; the event is absorbed or retried. */
    SAME_STATE,
    /** Reject the event without changing state. */
    REJECT
}
