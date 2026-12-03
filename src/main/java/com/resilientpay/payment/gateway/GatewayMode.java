package com.resilientpay.payment.gateway;

/**
 * Global availability mode of the fake gateway.
 *
 * <p>{@link #UP} returns the scripted result for the order or refund. {@link #DOWN} simulates a
 * gateway outage: payment queries become {@code UNREACHABLE}, close requests become retryable
 * failures, and refund submissions become retryable failures.
 */
public enum GatewayMode {
    UP,
    DOWN
}
