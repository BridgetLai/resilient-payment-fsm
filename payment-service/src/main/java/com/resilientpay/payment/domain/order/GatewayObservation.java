package com.resilientpay.payment.domain.order;

import java.time.Instant;

/**
 * Snapshot of what the payment gateway reported for an order at a point in time.
 *
 * @param status gateway observation result
 * @param paidAmountMinor amount actually captured by the gateway, or {@code null} when unknown
 * @param currency currency reported by the gateway, or {@code null} when unknown
 * @param merchantId merchant the gateway attributed the transaction to
 * @param orderNo order identifier the gateway reported
 * @param channelTxId gateway channel transaction identifier
 * @param observedAt instant the observation was taken
 */
public record GatewayObservation(
        ObservationStatus status,
        Long paidAmountMinor,
        String currency,
        String merchantId,
        String orderNo,
        String channelTxId,
        Instant observedAt) {}
