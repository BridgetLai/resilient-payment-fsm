package com.resilientpay.payment.security;

import java.util.Objects;

/**
 * Signature-related headers of an incoming webhook.
 *
 * <p>Values are copied verbatim from the HTTP request. The algorithm is taken from the dedicated
 * header only; a {@code sign_type} field inside the body is never consulted.
 *
 * @param signature {@code X-Signature} value, in hex or base64
 * @param signatureAlgorithm {@code X-Signature-Algorithm} value, e.g. {@code HMAC_SHA256}
 * @param timestamp {@code X-Timestamp} epoch-second value
 * @param nonce {@code X-Nonce} value, unique per request
 * @param keyId {@code X-Key-Id} value identifying the rotation key
 */
public record WebhookHeaders(
        String signature,
        String signatureAlgorithm,
        String timestamp,
        String nonce,
        String keyId) {

    public WebhookHeaders {
        Objects.requireNonNull(signature, "signature must not be null");
        Objects.requireNonNull(signatureAlgorithm, "signatureAlgorithm must not be null");
        Objects.requireNonNull(timestamp, "timestamp must not be null");
        Objects.requireNonNull(nonce, "nonce must not be null");
        Objects.requireNonNull(keyId, "keyId must not be null");
    }
}
