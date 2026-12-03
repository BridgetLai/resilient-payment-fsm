package com.resilientpay.payment.gateway;

import java.time.Instant;
import java.util.Objects;

/**
 * Snapshot of a refund query against the gateway.
 *
 * <p>{@link RefundObservationStatus#MATCH} and {@link RefundObservationStatus#MISMATCH} describe
 * a settled refund whose amount does or does not equal the requested amount. A mismatch is an
 * explicit anomaly for reconciliation; it is never silently treated as success.
 *
 * @param refundId refund id used as the gateway idempotency key
 * @param channelRefundId provider refund transaction id, or {@code null} when unavailable
 * @param status normalized refund observation status
 * @param settledAmountMinor amount settled by the provider, or {@code null} when unknown
 * @param currency ISO 4217 currency code, or {@code null} when unknown
 * @param failureCode provider failure code when the refund failed, otherwise {@code null}
 * @param observedAt instant the observation was taken
 */
public record GatewayRefundObservation(
        String refundId,
        String channelRefundId,
        RefundObservationStatus status,
        Long settledAmountMinor,
        String currency,
        String failureCode,
        Instant observedAt) {

    public GatewayRefundObservation {
        Objects.requireNonNull(refundId, "refundId");
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(observedAt, "observedAt");
        if (settledAmountMinor != null && settledAmountMinor < 0) {
            throw new IllegalArgumentException("settledAmountMinor must not be negative");
        }
    }

    /** Normalized refund query status. */
    public enum RefundObservationStatus {
        /** The refund settled for the requested amount. */
        MATCH,
        /** The refund settled for a different amount than requested. */
        MISMATCH,
        /** The refund is still processing. */
        PROCESSING,
        /** The refund failed at the provider. */
        FAILED,
        /** The provider does not know the refund id. */
        NOT_FOUND,
        /** The provider could not be reached. */
        UNREACHABLE
    }

    /**
     * Creates a settled refund that matches the requested amount.
     *
     * @param refundId refund id
     * @param channelRefundId provider refund transaction id
     * @param amountMinor settled amount in minor units
     * @param currency ISO 4217 currency code
     * @return a {@link RefundObservationStatus#MATCH} observation
     */
    public static GatewayRefundObservation matched(
            String refundId, String channelRefundId, long amountMinor, String currency) {
        return new GatewayRefundObservation(
                refundId,
                channelRefundId,
                RefundObservationStatus.MATCH,
                amountMinor,
                currency,
                null,
                Instant.now());
    }

    /**
     * Creates a settled refund that does not match the requested amount.
     *
     * @param refundId refund id
     * @param channelRefundId provider refund transaction id
     * @param amountMinor settled amount in minor units
     * @param currency ISO 4217 currency code
     * @return a {@link RefundObservationStatus#MISMATCH} observation
     */
    public static GatewayRefundObservation mismatched(
            String refundId, String channelRefundId, long amountMinor, String currency) {
        return new GatewayRefundObservation(
                refundId,
                channelRefundId,
                RefundObservationStatus.MISMATCH,
                amountMinor,
                currency,
                null,
                Instant.now());
    }

    /**
     * Creates a processing observation.
     *
     * @param refundId refund id
     * @return a {@link RefundObservationStatus#PROCESSING} observation
     */
    public static GatewayRefundObservation processing(String refundId) {
        return new GatewayRefundObservation(
                refundId, null, RefundObservationStatus.PROCESSING, null, null, null, Instant.now());
    }

    /**
     * Creates a failed observation.
     *
     * @param refundId refund id
     * @param failureCode provider failure code
     * @return a {@link RefundObservationStatus#FAILED} observation
     */
    public static GatewayRefundObservation failed(String refundId, String failureCode) {
        return new GatewayRefundObservation(
                refundId, null, RefundObservationStatus.FAILED, null, null, failureCode, Instant.now());
    }

    /**
     * Creates a not-found observation.
     *
     * @param refundId refund id
     * @return a {@link RefundObservationStatus#NOT_FOUND} observation
     */
    public static GatewayRefundObservation notFound(String refundId) {
        return new GatewayRefundObservation(
                refundId, null, RefundObservationStatus.NOT_FOUND, null, null, null, Instant.now());
    }

    /**
     * Creates an unreachable observation.
     *
     * @param refundId refund id
     * @return a {@link RefundObservationStatus#UNREACHABLE} observation
     */
    public static GatewayRefundObservation unreachable(String refundId) {
        return new GatewayRefundObservation(
                refundId, null, RefundObservationStatus.UNREACHABLE, null, null, null, Instant.now());
    }

    /**
     * Returns a copy of this observation stamped with a different observation time.
     *
     * @param newObservedAt instant the observation is considered to have been taken
     * @return the restamped observation
     */
    public GatewayRefundObservation withObservedAt(Instant newObservedAt) {
        return new GatewayRefundObservation(
                refundId,
                channelRefundId,
                status,
                settledAmountMinor,
                currency,
                failureCode,
                newObservedAt);
    }
}
