package com.resilientpay.payment.security;

import com.resilientpay.payment.config.SecurityProperties;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import org.springframework.stereotype.Component;

/**
 * Layer 0 orchestration for webhook authenticity.
 *
 * <p>The service canonicalises the request, selects a verifier from the configured algorithm
 * whitelist, verifies the signature in constant time, and finally performs the timestamp and nonce
 * checks. A forged request is rejected before its nonce is stored, so an attacker cannot consume a
 * legitimate nonce. The algorithm always comes from the {@code X-Signature-Algorithm} header and
 * configuration; a {@code sign_type} field in the payload is ignored.
 */
@Component
public class WebhookVerificationService {

    /** Canonical name for HMAC-SHA256. */
    static final String HMAC_SHA256 = "HMAC_SHA256";

    /** Canonical name for SHA256withRSA. */
    static final String RSA2 = "RSA2";

    private final WebhookCanonicalizer canonicalizer;
    private final ReplayGuard replayGuard;
    private final Map<String, SignatureVerifier> verifiers;

    public WebhookVerificationService(
            WebhookCanonicalizer canonicalizer,
            ReplayGuard replayGuard,
            SecurityProperties properties) {
        this.canonicalizer =
                Objects.requireNonNull(canonicalizer, "canonicalizer must not be null");
        this.replayGuard = Objects.requireNonNull(replayGuard, "replayGuard must not be null");
        this.verifiers = buildVerifiers(Objects.requireNonNull(properties, "properties must not be null"));
    }

    /**
     * Verifies a webhook signature and replay guard.
     *
     * @param headers signature headers from the request
     * @param rawBody raw request body exactly as received
     * @return details of the verified request
     * @throws SignatureVerificationException when the algorithm is not whitelisted, the timestamp
     *     is malformed, or the signature does not match
     * @throws ReplayRejectedException when the timestamp is stale or the nonce has been reused
     */
    public VerifiedWebhook verify(WebhookHeaders headers, byte[] rawBody) {
        Objects.requireNonNull(headers, "headers must not be null");
        Objects.requireNonNull(rawBody, "rawBody must not be null");

        String algorithm = normalize(headers.signatureAlgorithm());
        SignatureVerifier verifier = verifiers.get(algorithm);
        if (verifier == null) {
            throw new SignatureVerificationException(
                    "Unsupported webhook signature algorithm: " + headers.signatureAlgorithm());
        }

        long timestamp = parseTimestamp(headers.timestamp());
        String canonical =
                canonicalizer.canonicalize(headers.timestamp(), headers.nonce(), rawBody);
        if (!verifier.verify(canonical, headers.signature())) {
            throw new SignatureVerificationException("Invalid webhook signature");
        }
        replayGuard.checkAndStore(timestamp, headers.nonce());
        return new VerifiedWebhook(
                algorithm, timestamp, headers.nonce(), headers.keyId(), canonical);
    }

    private static Map<String, SignatureVerifier> buildVerifiers(SecurityProperties properties) {
        Map<String, SignatureVerifier> configured = new HashMap<>();
        for (String algorithm : properties.getWebhookAlgorithms()) {
            String normalized = normalize(algorithm);
            switch (normalized) {
                case HMAC_SHA256 -> {
                    if (!properties.getWebhookSecret().isBlank()) {
                        configured.put(
                                HMAC_SHA256,
                                new HmacSha256Verifier(properties.getWebhookSecret()));
                    }
                }
                case RSA2 -> {
                    if (!properties.getWebhookRsaPublicKey().isBlank()) {
                        configured.put(
                                RSA2, new Rsa2Verifier(properties.getWebhookRsaPublicKey()));
                    }
                }
                default ->
                        throw new IllegalArgumentException(
                                "Unsupported configured webhook algorithm: " + algorithm);
            }
        }
        return Map.copyOf(configured);
    }

    private static String normalize(String algorithm) {
        return algorithm.strip().toUpperCase(Locale.ROOT).replace('-', '_');
    }

    private static long parseTimestamp(String timestamp) {
        try {
            return Long.parseLong(timestamp.strip());
        } catch (NumberFormatException e) {
            throw new SignatureVerificationException("Webhook timestamp must be epoch seconds");
        }
    }
}
