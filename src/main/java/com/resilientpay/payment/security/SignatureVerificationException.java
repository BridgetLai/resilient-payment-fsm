package com.resilientpay.payment.security;

/**
 * Raised when a webhook signature or signature metadata is invalid.
 *
 * <p>This covers malformed headers, an algorithm outside the configured whitelist, and a digest
 * mismatch. Bad signatures are rejected before the replay guard stores anything, so a forged
 * request cannot burn a legitimate nonce.
 */
public class SignatureVerificationException extends RuntimeException {

    public SignatureVerificationException(String message) {
        super(message);
    }
}
