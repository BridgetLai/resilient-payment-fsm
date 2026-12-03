package com.resilientpay.payment.service;

/** Raised when another caller holds the order-creation idempotency claim. */
public class OrderCreationInProgressException extends RuntimeException {

    public OrderCreationInProgressException(String orderNo) {
        super("Order creation is already in progress for " + orderNo);
    }
}
