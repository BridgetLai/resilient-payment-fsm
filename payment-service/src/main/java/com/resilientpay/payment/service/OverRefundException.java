package com.resilientpay.payment.service;

/** Raised when an item refund exceeds the item's remaining refundable quantity or amount. */
public class OverRefundException extends RuntimeException {

    public OverRefundException(String message) {
        super(message);
    }
}
