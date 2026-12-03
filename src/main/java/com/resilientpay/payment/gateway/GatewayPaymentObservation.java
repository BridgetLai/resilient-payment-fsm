package com.resilientpay.payment.gateway;

import com.resilientpay.payment.domain.order.ObservationStatus;
import java.time.Instant;
import java.util.Objects;

/**
 * Immutable snapshot of what the external gateway reported for an order payment.
 *
 * <p>Amounts are always held in minor units. When the gateway reports {@code PAID} without an
 * amount, {@code paidAmountMinor} is {@code null}; callers must query again before synthesizing a
 * value, never derive it from the local order.
 *
 * @param status gateway observation status
 * @param paidAmountMinor amount captured by the gateway, or {@code null} when unknown
 * @param currency ISO 4217 currency code reported by the gateway, or {@code null} when unknown
 * @param merchantId merchant the gateway attributed the transaction to, or {@code null}
 * @param orderNo order identifier the gateway reported
 * @param channelTxId gateway channel transaction id, or {@code null} when not available
 * @param observedAt instant the observation was taken
 */
public record GatewayPaymentObservation(
        ObservationStatus status,
        Long paidAmountMinor,
        String currency,
        String merchantId,
        String orderNo,
        String channelTxId,
        Instant observedAt) {

    /** Default merchant id used by the deterministic fake and convenience factories. */
    public static final String DEFAULT_MERCHANT_ID = "M001";

    /** Default currency used by the deterministic fake and convenience factories. */
    public static final String DEFAULT_CURRENCY = "CNY";

    public GatewayPaymentObservation {
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(orderNo, "orderNo");
        Objects.requireNonNull(observedAt, "observedAt");
        if (paidAmountMinor != null && paidAmountMinor < 0) {
            throw new IllegalArgumentException("paidAmountMinor must not be negative");
        }
    }

    /**
     * Creates a paid observation with the default merchant and currency.
     *
     * @param orderNo order identifier
     * @param channelTxId gateway channel transaction id
     * @param amountMinor captured amount in minor units
     * @return the paid observation
     */
    public static GatewayPaymentObservation paid(
            String orderNo, String channelTxId, long amountMinor) {
        return paid(
                orderNo,
                channelTxId,
                amountMinor,
                DEFAULT_MERCHANT_ID,
                DEFAULT_CURRENCY,
                Instant.now());
    }

    /**
     * Creates a fully specified paid observation.
     *
     * @param orderNo order identifier
     * @param channelTxId gateway channel transaction id
     * @param amountMinor captured amount in minor units
     * @param merchantId merchant the gateway attributed the transaction to
     * @param currency ISO 4217 currency code
     * @param observedAt instant the observation was taken
     * @return the paid observation
     */
    public static GatewayPaymentObservation paid(
            String orderNo,
            String channelTxId,
            long amountMinor,
            String merchantId,
            String currency,
            Instant observedAt) {
        return new GatewayPaymentObservation(
                ObservationStatus.PAID,
                amountMinor,
                currency,
                merchantId,
                orderNo,
                channelTxId,
                observedAt);
    }

    /**
     * Creates an unpaid observation.
     *
     * @param orderNo order identifier
     * @return the unpaid observation
     */
    public static GatewayPaymentObservation unpaid(String orderNo) {
        return new GatewayPaymentObservation(
                ObservationStatus.UNPAID,
                null,
                DEFAULT_CURRENCY,
                DEFAULT_MERCHANT_ID,
                orderNo,
                null,
                Instant.now());
    }

    /**
     * Creates a closed observation.
     *
     * @param orderNo order identifier
     * @return the closed observation
     */
    public static GatewayPaymentObservation closed(String orderNo) {
        return new GatewayPaymentObservation(
                ObservationStatus.CLOSED,
                null,
                DEFAULT_CURRENCY,
                DEFAULT_MERCHANT_ID,
                orderNo,
                null,
                Instant.now());
    }

    /**
     * Creates an unreachable observation for a gateway timeout or connection error.
     *
     * @param orderNo order identifier
     * @return the unreachable observation
     */
    public static GatewayPaymentObservation unreachable(String orderNo) {
        return new GatewayPaymentObservation(
                ObservationStatus.UNREACHABLE, null, null, null, orderNo, null, Instant.now());
    }

    /**
     * Returns a copy of this observation stamped with a different observation time.
     *
     * @param newObservedAt instant the observation is considered to have been taken
     * @return the restamped observation
     */
    public GatewayPaymentObservation withObservedAt(Instant newObservedAt) {
        return new GatewayPaymentObservation(
                status, paidAmountMinor, currency, merchantId, orderNo, channelTxId, newObservedAt);
    }
}
