package com.resilientpay.payment.security;

import java.nio.charset.StandardCharsets;
import java.util.Objects;
import org.springframework.stereotype.Component;

/**
 * Builds the canonical string that webhook signatures cover.
 *
 * <p>The reference form is {@code timestamp + "\n" + nonce + "\n" + rawBody}. The raw body is
 * decoded as UTF-8 and is never re-serialised, so a callback is signed exactly as it was received.
 * The timestamp and nonce always come from headers, never from the body, which keeps the canonical
 * form independent of attacker-controlled JSON fields.
 */
@Component
public class WebhookCanonicalizer {

    private static final String SEPARATOR = "\n";

    /**
     * Builds the canonical signature input.
     *
     * @param timestamp epoch-second timestamp from the {@code X-Timestamp} header
     * @param nonce unique request nonce from the {@code X-Nonce} header
     * @param rawBody raw request body bytes
     * @return canonical string signed by the gateway
     */
    public String canonicalize(String timestamp, String nonce, byte[] rawBody) {
        Objects.requireNonNull(timestamp, "timestamp must not be null");
        Objects.requireNonNull(nonce, "nonce must not be null");
        Objects.requireNonNull(rawBody, "rawBody must not be null");
        return timestamp
                + SEPARATOR
                + nonce
                + SEPARATOR
                + new String(rawBody, StandardCharsets.UTF_8);
    }
}
