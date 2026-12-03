package com.resilientpay.payment.gateway;

import java.time.Instant;
import java.util.Objects;

/**
 * Normalized result of submitting an order for payment.
 *
 * <p>The gateway returns the channel transaction id synchronously, so one local order maps to
 * exactly one gateway transaction. An {@code ACCEPTED} result always carries the channel
 * transaction id and the payment-code expiry; a failure carries a stable failure code and no
 * transaction id.
 *
 * @param outcome acceptance classification
 * @param channelTxId gateway channel transaction id, present only when accepted
 * @param qrCode payment code to display, or {@code null} when the provider issues none
 * @param expiresAt instant the payment code expires, present only when accepted
 * @param failureCode gateway failure code, present only when not accepted
 */
public record GatewayInitiationResult(
        InitiationOutcome outcome,
        String channelTxId,
        String qrCode,
        Instant expiresAt,
        String failureCode) {

    /** How the gateway responded to a submission. */
    public enum InitiationOutcome {
        /** The gateway accepted the order and returned a payment code. */
        ACCEPTED,
        /** A transient failure; the same submission may be retried. */
        RETRYABLE,
        /** A definitive rejection; retrying the same request cannot succeed. */
        NON_RETRYABLE
    }

    public GatewayInitiationResult {
        Objects.requireNonNull(outcome, "outcome");
        if (outcome == InitiationOutcome.ACCEPTED) {
            if (channelTxId == null || channelTxId.isBlank()) {
                throw new IllegalArgumentException("accepted initiation requires a channelTxId");
            }
            Objects.requireNonNull(expiresAt, "expiresAt");
        } else if (failureCode == null || failureCode.isBlank()) {
            throw new IllegalArgumentException("a failed initiation requires a failureCode");
        }
    }

    /**
     * Creates an accepted result.
     *
     * @param channelTxId gateway channel transaction id
     * @param qrCode payment code, or {@code null} when the provider issues none
     * @param expiresAt payment-code expiry
     * @return accepted result
     */
    public static GatewayInitiationResult accepted(
            String channelTxId, String qrCode, Instant expiresAt) {
        return new GatewayInitiationResult(
                InitiationOutcome.ACCEPTED, channelTxId, qrCode, expiresAt, null);
    }

    /**
     * Creates a transient failure.
     *
     * @param failureCode stable failure code
     * @return retryable result
     */
    public static GatewayInitiationResult retryable(String failureCode) {
        return new GatewayInitiationResult(
                InitiationOutcome.RETRYABLE, null, null, null, failureCode);
    }

    /**
     * Creates a definitive rejection.
     *
     * @param failureCode stable failure code
     * @return non-retryable result
     */
    public static GatewayInitiationResult rejected(String failureCode) {
        return new GatewayInitiationResult(
                InitiationOutcome.NON_RETRYABLE, null, null, null, failureCode);
    }
}
