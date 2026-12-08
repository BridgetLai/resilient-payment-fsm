package com.resilientpay.payment.gateway;

/**
 * Request to submit a merchant order for payment.
 *
 * <p>The merchant order number is the gateway idempotency key: a repeated submission for the same
 * order must return the same channel transaction id and must never create a second transaction.
 *
 * @param orderNo merchant order number, also the gateway idempotency key
 * @param amountMinor amount to collect in minor currency units
 * @param currency ISO 4217 currency code
 */
public record InitiatePaymentCommand(String orderNo, long amountMinor, String currency) {

    public InitiatePaymentCommand {
        if (orderNo == null || orderNo.isBlank()) {
            throw new IllegalArgumentException("orderNo must not be blank");
        }
        if (amountMinor <= 0) {
            throw new IllegalArgumentException("amountMinor must be positive");
        }
        if (currency == null || currency.isBlank()) {
            throw new IllegalArgumentException("currency must not be blank");
        }
    }
}
