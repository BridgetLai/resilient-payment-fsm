package com.resilientpay.payment.security;

/**
 * Raised when a webhook is rejected by the replay guard.
 *
 * <p>The guard rejects timestamps outside the ±300 second window and nonces that have already been
 * seen. The web layer maps this to {@code 401 Unauthorized} without touching Redis or MySQL beyond
 * the nonce claim itself.
 */
public class ReplayRejectedException extends RuntimeException {

    public ReplayRejectedException(String message) {
        super(message);
    }
}
