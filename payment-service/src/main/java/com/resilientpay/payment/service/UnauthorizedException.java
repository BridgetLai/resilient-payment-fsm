package com.resilientpay.payment.service;

/** Raised when a request has no valid credential. */
public class UnauthorizedException extends RuntimeException {

    public UnauthorizedException(String message) {
        super(message);
    }
}
