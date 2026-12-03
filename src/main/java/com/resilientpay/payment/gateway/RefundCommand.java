package com.resilientpay.payment.gateway;

/**
 * Request to submit a refund to the payment gateway.
 *
 * <p>{@code refundId} is the gateway idempotency key: retrying the same refund after a transport
 * failure must reuse it so the provider can absorb the duplicate.
 *
 * @param orderNo merchant order number being refunded
 * @param refundId unique refund request id, also the gateway idempotency key
 * @param amountMinor refund amount in the smallest currency unit
 * @param currency ISO 4217 currency code
 */
public record RefundCommand(String orderNo, String refundId, long amountMinor, String currency) {

    public RefundCommand {
        requireNonBlank(orderNo, "orderNo");
        requireNonBlank(refundId, "refundId");
        requireNonBlank(currency, "currency");
        if (amountMinor <= 0) {
            throw new IllegalArgumentException("amountMinor must be positive");
        }
    }

    private static void requireNonBlank(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " must not be blank");
        }
    }
}
