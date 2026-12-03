package com.resilientpay.payment.service;

/**
 * One requested order line.
 *
 * <p>The client supplies only SKU and quantity; the server resolves the unit price from the
 * catalog and computes the order total.
 *
 * @param sku stock keeping unit
 * @param qty quantity ordered, greater than zero
 */
public record ItemCommand(String sku, int qty) {

    public ItemCommand {
        if (sku == null || sku.isBlank()) {
            throw new IllegalArgumentException("sku must not be blank");
        }
        if (qty <= 0) {
            throw new IllegalArgumentException("qty must be positive");
        }
    }
}
