package com.resilientpay.payment.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.resilientpay.payment.AbstractIntegrationTest;
import com.resilientpay.payment.domain.context.PaymentEventPayload;
import com.resilientpay.payment.domain.money.Money;
import com.resilientpay.payment.domain.order.OrderEvent;
import com.resilientpay.payment.domain.order.OrderItemSnapshot;
import com.resilientpay.payment.domain.order.OrderSnapshot;
import com.resilientpay.payment.domain.order.OrderState;
import com.resilientpay.payment.domain.refund.RefundStatus;
import com.resilientpay.payment.persistence.OrderFixtures;
import com.resilientpay.payment.persistence.entity.OrderEntity;
import com.resilientpay.payment.persistence.entity.OrderItemEntity;
import com.resilientpay.payment.persistence.entity.RefundOrderEntity;
import com.resilientpay.payment.persistence.entity.StoreInventoryEntity;
import com.resilientpay.payment.persistence.mapper.OrderMapper;
import com.resilientpay.payment.persistence.repository.AuditLogRepository;
import com.resilientpay.payment.persistence.repository.OrderItemRepository;
import com.resilientpay.payment.persistence.repository.OrderRepository;
import com.resilientpay.payment.persistence.repository.RefundOrderRepository;
import com.resilientpay.payment.persistence.repository.StoreInventoryRepository;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

/**
 * Exercises payment callbacks, duplicate absorption, and the late-payment refund loop.
 *
 * <p>Orders are created directly through repositories so the tests focus on callback handling.
 * Every test uses unique order, basket, and store identifiers because the containers are shared.
 */
class PaymentServiceTest extends AbstractIntegrationTest {

    @Autowired PaymentService payments;

    @Autowired OrderRepository orders;

    @Autowired OrderItemRepository orderItems;

    @Autowired OrderMapper mapper;

    @Autowired InventoryService inventory;

    @Autowired StoreInventoryRepository storeInventory;

    @Autowired RefundOrderRepository refunds;

    @Autowired AuditLogRepository audits;

    @Autowired TestAlertSink alerts;

    private String store;

    @BeforeEach
    void setUp() {
        store = "S-" + UUID.randomUUID();
        alerts.clear();
    }

    @Test
    void sameTxIdDuplicateIsIdempotent() {
        OrderEntity order = paidOrder();

        TransitionResult result = payments.onPaySuccess(paidPayload(order, order.getChannelTxId()));

        assertThat(result.status()).isEqualTo(OrderState.PAID);
        assertThat(result.duplicate()).isTrue();
    }

    @Test
    void mismatchedTxIdIsAnInvariantViolationAndDoesNotRefund() {
        OrderEntity order = paidOrder();

        TransitionResult result = payments.onPaySuccess(paidPayload(order, "tx-OTHER"));

        assertThat(result.status()).isEqualTo(OrderState.PAID);
        assertThat(result.duplicate()).isFalse();
        assertThat(refunds.findByOrderId(order.getId())).isEmpty();
        assertThat(alerts.contains("INVARIANT_TXID_MISMATCH")).isTrue();
        assertThat(audits.countByOrderAndEvent(order.getId(), "PAY_SUCCESS")).isZero();
    }

    @Test
    void payFailedReleasesReservationImmediately() {
        OrderEntity order = payingOrder();

        payments.onPayFailed(failedPayload(order));

        assertThat(orders.findById(order.getId()).orElseThrow().getStatus())
                .isEqualTo(OrderState.PAY_FAILED);
        assertThat(inventory.hasOpenReservations(order.getId())).isFalse();
    }

    @Test
    void latePaySuccessOnExpiredOrderCreatesAbnormalRefund() {
        OrderEntity order = expiredOrder();

        TransitionResult result = payments.onPaySuccess(paidPayload(order, order.getChannelTxId()));

        assertThat(result.status()).isEqualTo(OrderState.ABNORMAL_REFUNDING);
        List<RefundOrderEntity> created = refunds.findByOrderId(order.getId());
        assertThat(created).hasSize(1);
        RefundOrderEntity refund = created.get(0);
        assertThat(refund.getItem()).isNull();
        assertThat(refund.getAmountMinor()).isEqualTo(order.getOrderAmountMinor());
        assertThat(refund.getStatus()).isEqualTo(RefundStatus.IN_FLIGHT);
    }

    @Test
    void normalPaySuccessAllocatesThePaidAmountAcrossItems() {
        OrderEntity order = payingOrder();

        TransitionResult result = payments.onPaySuccess(paidPayload(order, order.getChannelTxId()));

        assertThat(result.status()).isEqualTo(OrderState.PAID);
        OrderEntity paid = orders.findById(order.getId()).orElseThrow();
        assertThat(paid.getPaidAmountMinor()).isEqualTo(paid.getOrderAmountMinor());
        List<OrderItemEntity> allocatedItems = orderItems.findByOrderId(order.getId());
        long allocated =
                allocatedItems.stream()
                        .mapToLong(OrderItemEntity::getRefundableAmountMinor)
                        .sum();
        assertThat(allocated).isEqualTo(paid.getOrderAmountMinor());
        assertThat(allocatedItems)
                .allSatisfy(item -> assertThat(item.getRefundableQty()).isEqualTo(item.getQty()));
        assertThat(inventory.hasOpenReservations(order.getId())).isFalse();
    }

    @Test
    void concurrentDuplicateCallbacksProduceOneTransition() throws Exception {
        OrderEntity order = payingOrder();
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(8)) {
            var futures =
                    IntStream.range(0, 8)
                            .mapToObj(
                                    i ->
                                            pool.submit(
                                                    () -> {
                                                        start.await();
                                                        return payments.onPaySuccess(
                                                                paidPayload(
                                                                        order,
                                                                        order.getChannelTxId()));
                                                    }))
                            .toList();
            start.countDown();
            for (var future : futures) {
                future.get();
            }
        }

        assertThat(audits.countByOrderAndEvent(order.getId(), "PAY_SUCCESS")).isEqualTo(1);
        assertThat(orders.findById(order.getId()).orElseThrow().getStatus())
                .isEqualTo(OrderState.PAID);
    }

    private OrderEntity paidOrder() {
        OrderEntity order = newOrder(OrderState.PAID);
        order.setPaidAmountMinor(order.getOrderAmountMinor());
        return orders.saveAndFlush(order);
    }

    private OrderEntity payingOrder() {
        OrderEntity order = newOrder(OrderState.PAYING);
        order = orders.saveAndFlush(order);
        OrderSnapshot snapshot = mapper.toSnapshot(order);
        inventory.reserve(snapshot, snapshot.items().stream().map(this::zeroed).toList());
        return order;
    }

    private OrderEntity expiredOrder() {
        return orders.saveAndFlush(newOrder(OrderState.EXPIRED));
    }

    private OrderEntity newOrder(OrderState status) {
        String orderNo = "P-" + UUID.randomUUID();
        OrderEntity order = OrderFixtures.newPayingOrder(orderNo);
        order.setStoreId(store);
        order.setBasketId("basket-" + orderNo);
        order.setStatus(status);
        order.setChannelTxId("tx-" + orderNo);
        order.setPaymentTimeoutAt(Instant.now().plusSeconds(300));
        seedPool("SKU-1", 10);
        seedPool("SKU-2", 10);
        return order;
    }

    private void seedPool(String sku, int allocated) {
        StoreInventoryEntity pool = new StoreInventoryEntity();
        pool.setStoreId(store);
        pool.setSku(sku);
        pool.setAllocatedQty(allocated);
        pool.setOnlineHoldQty(0);
        pool.setPosHoldQty(0);
        pool.setSafetyStock(0);
        storeInventory.saveAndFlush(pool);
    }

    private OrderItemSnapshot zeroed(OrderItemSnapshot item) {
        return new OrderItemSnapshot(
                item.id(), item.sku(), item.qty(), item.unitPriceMinor(), 0, 0L, item.version());
    }

    private PaymentEventPayload paidPayload(OrderEntity order, String channelTxId) {
        return new PaymentEventPayload(
                UUID.randomUUID().toString(),
                OrderEvent.PAY_SUCCESS,
                order.getMerchantId(),
                order.getOrderNo(),
                channelTxId,
                new Money(order.getCurrency(), order.getOrderAmountMinor()),
                Instant.now(),
                null);
    }

    private PaymentEventPayload failedPayload(OrderEntity order) {
        return new PaymentEventPayload(
                UUID.randomUUID().toString(),
                OrderEvent.PAY_FAILED,
                order.getMerchantId(),
                order.getOrderNo(),
                order.getChannelTxId(),
                null,
                Instant.now(),
                "PAY_FAILED");
    }

    /** Captures P1 alert codes raised by the pipeline or the payment service. */
    static final class TestAlertSink implements AlertSink {

        private final List<String> codes = new CopyOnWriteArrayList<>();

        @Override
        public void raise(String code, Map<String, Object> detail) {
            codes.add(code);
        }

        boolean contains(String code) {
            return codes.contains(code);
        }

        void clear() {
            codes.clear();
        }
    }

    /** Replaces the production alert sink with the test capture. */
    @TestConfiguration
    static class AlertCaptureConfiguration {

        @Bean
        @Primary
        TestAlertSink testAlertSink() {
            return new TestAlertSink();
        }
    }
}
