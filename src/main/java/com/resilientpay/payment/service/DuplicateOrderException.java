package com.resilientpay.payment.service;

/** Raised when an order number already exists with different order content. */
public class DuplicateOrderException extends RuntimeException {

    public DuplicateOrderException(String orderNo) {
        super("Order number already exists with different content: " + orderNo);
    }
}
