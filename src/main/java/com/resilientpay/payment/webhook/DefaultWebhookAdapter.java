package com.resilientpay.payment.webhook;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.resilientpay.payment.config.GatewayProperties;
import com.resilientpay.payment.domain.context.PaymentEventPayload;
import com.resilientpay.payment.domain.context.RefundEventPayload;
import com.resilientpay.payment.security.SignatureVerificationException;
import com.resilientpay.payment.security.VerifiedWebhook;
import com.resilientpay.payment.security.WebhookHeaders;
import com.resilientpay.payment.security.WebhookVerificationService;
import com.resilientpay.payment.web.MalformedJsonException;
import java.io.IOException;
import java.util.Map;
import java.util.Objects;
import org.springframework.stereotype.Component;

/**
 * Default channel adapter for the reference webhook format.
 *
 * <p>It maps {@code X-Signature}, {@code X-Signature-Algorithm}, {@code X-Timestamp},
 * {@code X-Nonce}, and {@code X-Key-Id} to the generic verifier and parses the normalized JSON
 * payloads. A real provider adapter replaces this class for its own channel.
 */
@Component
public class DefaultWebhookAdapter implements WebhookAdapter {

    private static final String SIGNATURE = "X-Signature";
    private static final String ALGORITHM = "X-Signature-Algorithm";
    private static final String TIMESTAMP = "X-Timestamp";
    private static final String NONCE = "X-Nonce";
    private static final String KEY_ID = "X-Key-Id";

    private final WebhookVerificationService verification;
    private final ObjectMapper objectMapper;
    private final GatewayProperties gatewayProperties;

    public DefaultWebhookAdapter(
            WebhookVerificationService verification,
            ObjectMapper objectMapper,
            GatewayProperties gatewayProperties) {
        this.verification = Objects.requireNonNull(verification, "verification");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
        this.gatewayProperties = Objects.requireNonNull(gatewayProperties, "gatewayProperties");
    }

    @Override
    public String channel() {
        return gatewayProperties.getDefaultChannel();
    }

    @Override
    public VerifiedWebhook verify(Map<String, String> headers, byte[] rawBody) {
        return verification.verify(
                new WebhookHeaders(
                        required(headers, SIGNATURE),
                        required(headers, ALGORITHM),
                        required(headers, TIMESTAMP),
                        required(headers, NONCE),
                        optional(headers, KEY_ID)),
                rawBody);
    }

    @Override
    public PaymentEventPayload parsePayment(byte[] rawBody) {
        try {
            return objectMapper.readValue(rawBody, PaymentEventPayload.class);
        } catch (IOException ex) {
            throw new MalformedJsonException("Malformed payment webhook body", ex);
        }
    }

    @Override
    public RefundEventPayload parseRefund(byte[] rawBody) {
        try {
            return objectMapper.readValue(rawBody, RefundEventPayload.class);
        } catch (IOException ex) {
            throw new MalformedJsonException("Malformed refund webhook body", ex);
        }
    }

    private static String required(Map<String, String> headers, String name) {
        String value = header(headers, name);
        if (value == null || value.isBlank()) {
            throw new SignatureVerificationException("Missing webhook header: " + name);
        }
        return value;
    }

    private static String optional(Map<String, String> headers, String name) {
        String value = header(headers, name);
        return value == null ? "" : value;
    }

    private static String header(Map<String, String> headers, String name) {
        String value = headers.get(name);
        if (value != null) {
            return value;
        }
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if (entry.getKey().equalsIgnoreCase(name)) {
                return entry.getValue();
            }
        }
        return null;
    }
}
