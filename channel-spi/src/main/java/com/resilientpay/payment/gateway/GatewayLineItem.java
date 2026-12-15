package com.resilientpay.payment.gateway;

/**
 * One optional line item sent to a payment channel.
 *
 * @param sku merchant SKU
 * @param name optional display name
 * @param qty quantity
 * @param unitPriceMinor unit price in minor currency units
 */
public record GatewayLineItem(String sku, String name, int qty, long unitPriceMinor) {}

