package com.resilientpay.payment.domain.context;

import com.resilientpay.payment.domain.money.Money;
import com.resilientpay.payment.domain.order.OrderEvent;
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
 */
public record RefundEventPayload(
        String eventId,
        OrderEvent eventType,
        String merchantId,
        String orderNo,
        String refundId,
        Money settledAmount,
        String failureCode,
        Instant settledAt) {}
