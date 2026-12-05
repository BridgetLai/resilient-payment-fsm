package com.resilientpay.payment.web;

/** Raised when a request body is not valid JSON. */
public class MalformedJsonException extends RuntimeException {

    public MalformedJsonException(String message, Throwable cause) {
        super(message, cause);
    }
}
