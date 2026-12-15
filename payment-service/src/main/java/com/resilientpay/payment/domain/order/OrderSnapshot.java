package com.resilientpay.payment.domain.order;

import com.resilientpay.payment.domain.refund.RefundSnapshot;
import java.time.Instant;
import java.util.List;

/**
 * Immutable snapshot of an order and its children at the time a transition is evaluated.
 *
 * <p>The item and refund lists are defensively copied and exposed as unmodifiable lists.
 *
 * @param id order identifier
 * @param orderNo business order number
 * @param merchantId merchant identifier
 * @param channel payment channel code
 * @param storeId store identifier
 * @param terminalId POS terminal identifier
 * @param basketId basket identifier
 * @param currency order currency
 * @param orderAmountMinor order amount in minor currency units
 * @param paidAmountMinor amount captured by the gateway, or {@code null} when unpaid
 * @param channelTxId gateway channel transaction identifier
 * @param status current order state
 * @param version optimistic locking version
 * @param needReconcile whether the order requires reconciliation
 * @param gatewayClosed whether the gateway transaction is confirmed closed
 * @param paymentTimeoutAt payment deadline
 * @param payFailedAt instant the payment failed
 * @param items order items
 * @param refunds refunds recorded for the order
 * @param channelMerchantId acquiring-channel merchant account
 * @param terminalType client terminal type
 * @param orderLineMode order line mode
 * @param description optional order description
 */
public record OrderSnapshot(
        long id,
        String orderNo,
        String merchantId,
        String channel,
        String storeId,
        String terminalId,
        String basketId,
        String currency,
        long orderAmountMinor,
        Long paidAmountMinor,
        String channelTxId,
        OrderState status,
        long version,
        boolean needReconcile,
        boolean gatewayClosed,
        Instant paymentTimeoutAt,
        Instant payFailedAt,
        List<OrderItemSnapshot> items,
        List<RefundSnapshot> refunds,
        String channelMerchantId,
        TerminalType terminalType,
        OrderLineMode orderLineMode,
        String description) {

    public OrderSnapshot {
        items = List.copyOf(items);
        refunds = List.copyOf(refunds);
    }
}
