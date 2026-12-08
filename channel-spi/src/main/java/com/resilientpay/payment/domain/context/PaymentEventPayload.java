package com.resilientpay.payment.domain.context;

import com.resilientpay.payment.domain.money.Money;
import com.resilientpay.payment.domain.order.OrderEvent;
import java.time.Instant;

/**
 * Verified payment callback payload.
 *
 * <p>This shape mirrors the payment webhook contract in {@code docs/api.md}. It carries only
 * data that has already passed signature and replay verification.
 *
 * @param eventId gateway event identifier
 * @param eventType {@link OrderEvent#PAY_SUCCESS} or {@link OrderEvent#PAY_FAILED}
 * @param merchantId merchant identifier
 * @param orderNo order identifier
 * @param channelTxId gateway channel transaction identifier
 * @param paidAmount captured amount, or {@code null} for a failure callback
 * @param paidAt instant the gateway reports the payment happened, or {@code null}
 * @param failureCode gateway failure code, or {@code null}
 */
public record PaymentEventPayload(
        String eventId,
        OrderEvent eventType,
        String merchantId,
        String orderNo,
        String channelTxId,
        Money paidAmount,
        Instant paidAt,
        String failureCode) {}
