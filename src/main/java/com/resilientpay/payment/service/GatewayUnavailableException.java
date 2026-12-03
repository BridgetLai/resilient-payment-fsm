package com.resilientpay.payment.service;

/**
 * Raised when the payment gateway cannot issue or confirm a payment code.
 *
 * <p>The request is retryable; no partial order state is rolled back when this is raised after
 * the order has been committed.
 */
public class GatewayUnavailableException extends RuntimeException {

    public GatewayUnavailableException(String message) {
        super(message);
    }
}
