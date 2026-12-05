package com.resilientpay.payment.service;

/** Raised when the FSM rejects an event for the order's current state. */
public class InvalidTransitionException extends RuntimeException {

    public InvalidTransitionException(String reason) {
        super(reason);
    }
}
