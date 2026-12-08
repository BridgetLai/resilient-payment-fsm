package com.resilientpay.payment.service;

/** Raised when an order is not visible to the caller. */
public class OrderNotFoundException extends RuntimeException {

    public OrderNotFoundException(String orderNo) {
        super("Order not found: " + orderNo);
    }
}
