package com.resilientpay.payment.service;

/** Raised when the caller is not allowed to perform the requested order action. */
public class ForbiddenException extends RuntimeException {

    public ForbiddenException(String message) {
        super(message);
    }
}
