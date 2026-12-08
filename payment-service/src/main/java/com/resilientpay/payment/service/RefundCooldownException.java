package com.resilientpay.payment.service;

/** Raised when the refund cooldown rejects a repeated request inside its window. */
public class RefundCooldownException extends RuntimeException {

    public RefundCooldownException(String message) {
        super(message);
    }
}
