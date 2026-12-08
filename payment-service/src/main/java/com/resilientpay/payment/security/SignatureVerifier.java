package com.resilientpay.payment.security;

import java.util.Base64;
import java.util.HexFormat;

/**
 * Common contract for webhook signature verification.
 *
 * <p>Implementations must compare signatures without short-circuiting on the first differing byte.
 * Signatures may arrive as hexadecimal or base64, as documented in {@code docs/api.md}; the shared
 * {@link #decode(String)} helper accepts either and returns {@code null} for malformed input so
 * callers can reject without throwing.
 */
public interface SignatureVerifier {

    /**
     * Verifies a signature over the canonical string.
     *
     * @param canonical canonical string built by {@link WebhookCanonicalizer}
     * @param signature signature sent by the gateway, in hex or base64
     * @return {@code true} only when the signature is valid
     */
    boolean verify(String canonical, String signature);

    /**
     * Decodes a signature supplied as hex or base64.
     *
     * <p>Hex is attempted first because a hex digest is also syntactically plausible base64.
     *
     * @param signature signature text, possibly null or blank
     * @return decoded signature bytes, or {@code null} when the input cannot be decoded
     */
    static byte[] decode(String signature) {
        if (signature == null) {
            return null;
        }
        String trimmed = signature.strip();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (trimmed.matches("[0-9a-fA-F]+") && trimmed.length() % 2 == 0) {
            try {
                return HexFormat.of().parseHex(trimmed);
            } catch (IllegalArgumentException ignored) {
                // Fall through to base64 decoding.
            }
        }
        try {
            return Base64.getDecoder().decode(trimmed);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
