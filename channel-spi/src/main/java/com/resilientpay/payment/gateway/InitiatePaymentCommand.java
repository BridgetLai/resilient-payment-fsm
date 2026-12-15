package com.resilientpay.payment.gateway;

import java.util.List;

/**
 * Request to submit a merchant order for payment.
 *
 * <p>The merchant order number is the gateway idempotency key: a repeated submission for the same
 * order must return the same channel transaction id and must never create a second transaction.
 *
 * @param orderNo merchant order number, also the gateway idempotency key
 * @param amountMinor amount to collect in minor currency units
 * @param currency ISO 4217 currency code
 * @param lineItems optional SKU line items; empty for amount-only orders
 */
public record InitiatePaymentCommand(
        String orderNo, long amountMinor, String currency, List<GatewayLineItem> lineItems) {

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
        lineItems = lineItems == null ? List.of() : List.copyOf(lineItems);
    }

    /**
     * Creates a command without line items.
     *
     * @param orderNo merchant order number
     * @param amountMinor amount in minor currency units
     * @param currency ISO 4217 currency code
     */
    public InitiatePaymentCommand(String orderNo, long amountMinor, String currency) {
        this(orderNo, amountMinor, currency, List.of());
    }
}
