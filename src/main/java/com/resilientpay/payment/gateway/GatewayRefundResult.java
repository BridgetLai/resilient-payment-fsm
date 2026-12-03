package com.resilientpay.payment.gateway;

import java.util.Objects;

/**
 * Result of submitting a refund request to the gateway.
 *
 * <p>The synchronous call reports delivery acceptance only, never settlement. Settlement always
 * arrives through the signed refund callback. A non-retryable rejection must skip the retry
 * window and drive the order into manual resolution.
 *
 * @param acceptance normalized refund acceptance result
 * @param failureCode provider failure code when the request was not accepted, otherwise
 *     {@code null}
 */
public record GatewayRefundResult(RefundAcceptance acceptance, String failureCode) {

    public GatewayRefundResult {
        Objects.requireNonNull(acceptance, "acceptance");
    }

    /** Normalized refund submission result. */
    public enum RefundAcceptance {
        /** The gateway accepted the refund request; settlement is asynchronous. */
        ACCEPTED,
        /** A transient failure that may succeed on retry with the same refund id. */
        RETRYABLE_FAILURE,
        /** A definitive rejection that must not consume retries. */
        NON_RETRYABLE_REJECTION
    }

    /**
     * Creates an accepted refund result.
     *
     * @return an {@link RefundAcceptance#ACCEPTED} result
     */
    public static GatewayRefundResult accepted() {
        return new GatewayRefundResult(RefundAcceptance.ACCEPTED, null);
    }

    /**
     * Creates a retryable refund failure.
     *
     * @param failureCode provider failure code
     * @return a {@link RefundAcceptance#RETRYABLE_FAILURE} result
     */
    public static GatewayRefundResult retryable(String failureCode) {
        return new GatewayRefundResult(RefundAcceptance.RETRYABLE_FAILURE, failureCode);
    }

    /**
     * Creates a non-retryable refund rejection.
     *
     * @param failureCode provider failure code
     * @return a {@link RefundAcceptance#NON_RETRYABLE_REJECTION} result
     */
    public static GatewayRefundResult rejected(String failureCode) {
        return new GatewayRefundResult(RefundAcceptance.NON_RETRYABLE_REJECTION, failureCode);
    }
}
