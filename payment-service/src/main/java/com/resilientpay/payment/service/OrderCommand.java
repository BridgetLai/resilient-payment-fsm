package com.resilientpay.payment.service;

import com.resilientpay.payment.domain.order.OrderLineMode;
import com.resilientpay.payment.domain.order.TerminalType;
import java.util.List;

/**
 * Request to create one order.
 *
 * <p>The token-binding check is performed by the web layer. Prices come from {@link PriceCatalog}
 * for SKU orders, or directly from {@code amountMinor} for amount-only orders. The merchant is
 * supplied by the authenticated principal and falls back to the channel merchant for legacy
 * callers.
 *
 * @param orderNo merchant order number; globally unique and the gateway idempotency key
 * @param merchantId platform tenant, or {@code null} to fall back to the channel merchant
 * @param storeId store in which the sale happens, or {@code null} for non-POS terminals
 * @param terminalId terminal identifier, or {@code null} for non-POS terminals
 * @param basketId basket identifier, or {@code null} when the terminal has no basket
 * @param currency ISO 4217 currency code
 * @param terminalType client terminal type, or {@code null} to use the default policy
 * @param orderLineMode order line mode, or {@code null} to infer from the request
 * @param amountMinor amount for an amount-only order, or {@code null} for SKU lines
 * @param description optional order description
 * @param items requested SKU lines
 * @param actor cashier or terminal that created the order
 * @param channel payment channel code, or {@code null} for the default channel
 */
public record OrderCommand(
        String orderNo,
        String merchantId,
        String storeId,
        String terminalId,
        String basketId,
        String currency,
        TerminalType terminalType,
        OrderLineMode orderLineMode,
        Long amountMinor,
        String description,
        List<ItemCommand> items,
        String actor,
        String channel) {

    public OrderCommand {
        items = items == null ? List.of() : List.copyOf(items);
        channel = channel == null || channel.isBlank() ? "default" : channel;
    }

    /**
     * Creates a command for a legacy caller with the default payment channel.
     *
     * @param orderNo merchant order number
     * @param storeId store identifier
     * @param terminalId terminal identifier
     * @param basketId basket identifier
     * @param currency ISO 4217 currency code
     * @param items requested lines
     * @param actor cashier or terminal
     */
    public OrderCommand(
            String orderNo,
            String storeId,
            String terminalId,
            String basketId,
            String currency,
            List<ItemCommand> items,
            String actor) {
        this(
                orderNo,
                null,
                storeId,
                terminalId,
                basketId,
                currency,
                null,
                null,
                null,
                null,
                items,
                actor,
                "default");
    }

    /**
     * Creates a command for a legacy caller with an explicit channel.
     *
     * @param orderNo merchant order number
     * @param storeId store identifier
     * @param terminalId terminal identifier
     * @param basketId basket identifier
     * @param currency ISO 4217 currency code
     * @param items requested lines
     * @param actor cashier or terminal
     * @param channel payment channel code
     */
    public OrderCommand(
            String orderNo,
            String storeId,
            String terminalId,
            String basketId,
            String currency,
            List<ItemCommand> items,
            String actor,
            String channel) {
        this(
                orderNo,
                null,
                storeId,
                terminalId,
                basketId,
                currency,
                null,
                null,
                null,
                null,
                items,
                actor,
                channel);
    }
}
