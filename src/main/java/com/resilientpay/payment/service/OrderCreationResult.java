package com.resilientpay.payment.service;

import com.resilientpay.payment.domain.order.OrderSnapshot;
import java.time.Instant;
import java.util.Objects;

/**
 * Result of an order-creation request, including the payment code details the POS needs.
 *
 * <p>{@code duplicate} distinguishes a fresh creation from a repeated request that returned the
 * existing order. The payment code and expiry are present only while the order is still
 * {@code PAYING}; a duplicate request for a terminal order has no payment to display.
 *
 * @param order persisted order snapshot
 * @param duplicate whether the order already existed when the request arrived
 * @param qrCode payment code to display, or {@code null} when unavailable
 * @param paymentExpiresAt instant the payment code expires, or {@code null} when unavailable
 */
public record OrderCreationResult(
        OrderSnapshot order, boolean duplicate, String qrCode, Instant paymentExpiresAt) {

    public OrderCreationResult {
        Objects.requireNonNull(order, "order");
    }
}
