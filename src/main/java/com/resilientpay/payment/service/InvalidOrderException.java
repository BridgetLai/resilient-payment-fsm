package com.resilientpay.payment.service;

/** Raised when an order request fails field validation. */
public class InvalidOrderException extends RuntimeException {

    public InvalidOrderException(String message) {
        super(message);
    }
}
