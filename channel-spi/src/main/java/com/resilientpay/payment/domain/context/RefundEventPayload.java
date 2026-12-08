package com.resilientpay.payment.domain.context;

import com.resilientpay.payment.domain.money.Money;
import com.resilientpay.payment.domain.order.OrderEvent;
import com.resilientpay.payment.domain.refund.RefundFailureKind;
import java.time.Instant;

/**
 * Verified refund callback payload.
 *
 * <p>This shape mirrors the refund webhook contract in {@code docs/api.md}. It carries only data
 * that has already passed signature and replay verification.
 *
 * @param eventId gateway event identifier
 * @param eventType {@link OrderEvent#REFUND_CALLBACK_SUCCESS} or
 *     {@link OrderEvent#REFUND_CALLBACK_FAILED}
 * @param merchantId merchant identifier
 * @param orderNo order identifier
 * @param refundId gateway refund identifier
 * @param settledAmount settled amount, or {@code null} for a failure callback
 * @param failureCode gateway failure code, or {@code null}
 * @param settledAt instant the gateway reports settlement, or {@code null}
 * @param failureKind normalized retry classification supplied by the channel adapter, or
 *     {@code null} when the callback is not a failure / the adapter omitted it
 */
public record RefundEventPayload(
        String eventId,
        OrderEvent eventType,
        String merchantId,
        String orderNo,
        String refundId,
        Money settledAmount,
        String failureCode,
        Instant settledAt,
        RefundFailureKind failureKind) {

    /**
     * Creates a payload without a normalized failure classification.
     *
     * @param eventId gateway event identifier
     * @param eventType callback event type
     * @param merchantId merchant identifier
     * @param orderNo order identifier
     * @param refundId refund identifier
     * @param settledAmount settled amount, or {@code null}
     * @param failureCode gateway failure code, or {@code null}
     * @param settledAt settlement instant, or {@code null}
     */
    public RefundEventPayload(
            String eventId,
            OrderEvent eventType,
            String merchantId,
            String orderNo,
            String refundId,
            Money settledAmount,
            String failureCode,
            Instant settledAt) {
        this(
                eventId,
                eventType,
                merchantId,
                orderNo,
                refundId,
                settledAmount,
                failureCode,
                settledAt,
                null);
    }
}
