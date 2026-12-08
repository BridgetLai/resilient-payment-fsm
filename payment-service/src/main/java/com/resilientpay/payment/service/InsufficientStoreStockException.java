package com.resilientpay.payment.service;

/** Raised when the local store pool cannot cover an order under the conflict policy. */
public class InsufficientStoreStockException extends RuntimeException {

    public InsufficientStoreStockException(String orderNo) {
        super("Insufficient store stock for order " + orderNo);
    }
}
