package com.resilientpay.payment.persistence;

import com.resilientpay.payment.domain.order.OrderState;
import com.resilientpay.payment.persistence.entity.OrderEntity;
import com.resilientpay.payment.persistence.entity.OrderItemEntity;
import java.time.Instant;

/**
 * Builds persistence entities for round-trip tests.
 *
 * <p>The default order has two items whose total equals the order amount, so refund and inventory
 * tests can reuse the same shape.
 */
public final class OrderFixtures {

    private static final Instant PAYMENT_TIMEOUT = Instant.parse("2026-12-03T12:05:00Z");

    private OrderFixtures() {}

    /**
     * Creates an unsaved PAYING order with two items.
     *
     * @param orderNo unique business order number
     * @return unsaved order entity
     */
    public static OrderEntity newPayingOrder(String orderNo) {
        OrderEntity order = new OrderEntity();
        order.setOrderNo(orderNo);
        order.setMerchantId("M001");
        order.setChannelMerchantId("M001");
        order.setChannel("default");
        order.setStoreId("S001");
        order.setTerminalId("T01");
        order.setBasketId("basket-" + orderNo);
        order.setCurrency("CNY");
        order.setOrderAmountMinor(12800L);
        order.setStatus(OrderState.PAYING);
        order.setPaymentTimeoutAt(PAYMENT_TIMEOUT);
        order.setNeedReconcile(false);
        order.setGatewayClosed(false);

        OrderItemEntity first = new OrderItemEntity();
        first.setSku("SKU-1");
        first.setQty(1);
        first.setUnitPriceMinor(4800L);
        first.setRefundableQty(1);
        first.setRefundableAmountMinor(4800L);
        order.addItem(first);

        OrderItemEntity second = new OrderItemEntity();
        second.setSku("SKU-2");
        second.setQty(2);
        second.setUnitPriceMinor(4000L);
        second.setRefundableQty(2);
        second.setRefundableAmountMinor(8000L);
        order.addItem(second);

        return order;
    }
}
