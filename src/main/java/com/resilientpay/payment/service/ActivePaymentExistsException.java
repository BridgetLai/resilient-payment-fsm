package com.resilientpay.payment.service;

/**
 * Raised when a basket already has an order in {@code PAYING} or {@code AMOUNT_MISMATCH}.
 *
 * <p>Only those two states block a new order for the same basket; a failed, closed, or expired
 * order never prevents re-collection.
 */
public class ActivePaymentExistsException extends RuntimeException {

    private final String existingOrderNo;

    public ActivePaymentExistsException(String existingOrderNo) {
        super("An active payment already exists for this basket: " + existingOrderNo);
        this.existingOrderNo = existingOrderNo;
    }

    public String existingOrderNo() {
        return existingOrderNo;
    }
}
