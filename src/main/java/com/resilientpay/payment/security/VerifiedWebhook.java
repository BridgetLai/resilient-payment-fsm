package com.resilientpay.payment.security;

import java.util.Objects;

/**
 * Result of a successful webhook signature and replay check.
 *
 * <p>Returned only after the signature matched and the nonce was claimed. Downstream layers can use
 * these values for audit records without re-reading untrusted headers.
 *
 * @param algorithm algorithm that actually verified the request
 * @param timestampEpochSeconds validated epoch-second timestamp
 * @param nonce claimed nonce
 * @param keyId key identifier used for rotation and audit
 * @param canonical canonical string that was signed
 */
public record VerifiedWebhook(
        String algorithm,
        long timestampEpochSeconds,
        String nonce,
        String keyId,
        String canonical) {

    public VerifiedWebhook {
        Objects.requireNonNull(algorithm, "algorithm must not be null");
        Objects.requireNonNull(nonce, "nonce must not be null");
        Objects.requireNonNull(keyId, "keyId must not be null");
        Objects.requireNonNull(canonical, "canonical must not be null");
    }
}
