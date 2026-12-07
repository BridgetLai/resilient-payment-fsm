package com.resilientpay.payment.webhook;

import com.resilientpay.payment.domain.context.PaymentEventPayload;
import com.resilientpay.payment.domain.context.RefundEventPayload;
import com.resilientpay.payment.security.VerifiedWebhook;
import java.util.Map;

/**
 * Channel-specific webhook boundary.
 *
 * <p>The adapter owns vendor header names, canonical string rules, signature algorithms, and
 * payload parsing. The core controller sees only the normalized {@link VerifiedWebhook} and the
 * normalized payment/refund payloads.
 */
public interface WebhookAdapter {

    /**
     * Returns the channel code this adapter serves.
     *
     * @return stable channel code, for example {@code jdpay} or {@code default}
     */
    String channel();

    /**
     * Verifies the callback signature and replay guard.
     *
     * @param headers request headers, keyed by their wire names
     * @param rawBody raw request body
     * @return verified webhook metadata
     */
    VerifiedWebhook verify(Map<String, String> headers, byte[] rawBody);

    /**
     * Parses a payment callback into the normalized payload.
     *
     * @param rawBody raw request body
     * @return normalized payment payload
     */
    PaymentEventPayload parsePayment(byte[] rawBody);

    /**
     * Parses a refund callback into the normalized payload.
     *
     * @param rawBody raw request body
     * @return normalized refund payload
     */
    RefundEventPayload parseRefund(byte[] rawBody);
}
