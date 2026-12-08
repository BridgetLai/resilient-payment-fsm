package com.resilientpay.payment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.resilientpay.payment.AbstractIntegrationTest;
import com.resilientpay.payment.domain.order.OrderSnapshot;
import com.resilientpay.payment.domain.order.OrderState;
import com.resilientpay.payment.gateway.FakePaymentGateway;
import com.resilientpay.payment.gateway.GatewayMode;
import com.resilientpay.payment.gateway.GatewayScenario;
import com.resilientpay.payment.persistence.OrderFixtures;
import com.resilientpay.payment.persistence.entity.OrderEntity;
import com.resilientpay.payment.persistence.entity.OutboxEventEntity;
import com.resilientpay.payment.persistence.entity.StoreInventoryEntity;
import com.resilientpay.payment.persistence.mapper.OrderMapper;
import com.resilientpay.payment.persistence.repository.OrderRepository;
import com.resilientpay.payment.persistence.repository.OutboxEventRepository;
import com.resilientpay.payment.persistence.repository.RefundOrderRepository;
import com.resilientpay.payment.persistence.repository.StoreInventoryRepository;
import com.resilientpay.payment.web.AuthPrincipal;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Exercises cashier cancellation, manager force close, expiry, and terminal reconciliation.
 *
 * <p>The fake gateway supplies the observation every path needs; orders and pools use unique
 * business keys because the containers are shared across test classes.
 */
class OrderLifecycleServiceTest extends AbstractIntegrationTest {

    private static final String ORDER_AGGREGATE = "ORDER";
    private static final String TASK_CLOSE_ORDER = "CLOSE_ORDER";
    private static final String TASK_STATUS_CHECK = "STATUS_CHECK";

    @Autowired OrderLifecycleService lifecycle;

    @Autowired OrderRepository orders;

    @Autowired OrderMapper mapper;

    @Autowired InventoryService inventory;

    @Autowired StoreInventoryRepository storeInventory;

    @Autowired OutboxEventRepository outbox;

    @Autowired RefundOrderRepository refunds;

    @Autowired FakePaymentGateway gateway;

    private String store;
    private String orderNo;

    @BeforeEach
    void setUp() {
        String suffix = UUID.randomUUID().toString();
        store = "S-" + suffix;
        orderNo = "L-" + suffix;
        gateway.reset();
    }

    @Test
    void rule5a_cashierCancelQueriesGatewayAndCloses() {
        OrderEntity order = payingOrder(Instant.now().plusSeconds(300));
        gateway.script(GatewayScenario.UNPAID, orderNo);

        TransitionResult result =
                lifecycle.cancel(orderNo, "CUSTOMER_CHANGED_MIND", cashier());

        assertThat(result.status()).isEqualTo(OrderState.CLOSED);
        assertThat(outboxFor(order, TASK_CLOSE_ORDER)).isNotEmpty();
        assertThat(inventory.hasOpenReservations(order.getId())).isFalse();
    }

    @Test
    void rule5d_cancelOnUnreachableGatewayKeepsState() {
        OrderEntity order = payingOrder(Instant.now().plusSeconds(300));
        gateway.setMode(GatewayMode.DOWN);

        assertThatThrownBy(() -> lifecycle.cancel(orderNo, "CUSTOMER_CHANGED_MIND", cashier()))
                .isInstanceOf(GatewayUnavailableException.class);

        assertThat(orders.findById(order.getId()).orElseThrow().getStatus())
                .isEqualTo(OrderState.PAYING);
        assertThat(outboxFor(order, TASK_CLOSE_ORDER)).isEmpty();
        assertThat(inventory.hasOpenReservations(order.getId())).isTrue();
    }

    @Test
    void rule7_forceCloseRequiresManagerToken() {
        OrderEntity order = payingOrder(Instant.now().plusSeconds(300));

        assertThatThrownBy(() -> lifecycle.forceClose(orderNo, "OUTAGE", cashier(), null))
                .isInstanceOf(ForbiddenException.class);

        assertThat(orders.findById(order.getId()).orElseThrow().getStatus())
                .isEqualTo(OrderState.PAYING);
    }

    @Test
    void rule7_forceCloseReleasesInventoryAndQueuesCloseAndStatusCheck() {
        OrderEntity order = payingOrder(Instant.now().plusSeconds(300));

        TransitionResult result = lifecycle.forceClose(orderNo, "OUTAGE", manager(), null);

        assertThat(result.status()).isEqualTo(OrderState.FORCE_CLOSED);
        OrderEntity closed = orders.findById(order.getId()).orElseThrow();
        assertThat(closed.isNeedReconcile()).isTrue();
        assertThat(inventory.hasOpenReservations(order.getId())).isFalse();
        assertThat(outboxFor(order, TASK_CLOSE_ORDER)).isNotEmpty();
        assertThat(outboxFor(order, TASK_STATUS_CHECK)).isNotEmpty();
    }

    @Test
    void rule16d_expiredOrderWithPaidObservationRefunds() {
        OrderEntity order = expiredOrder();
        gateway.script(GatewayScenario.PAID, orderNo, order.getOrderAmountMinor());

        TransitionResult result = lifecycle.statusCheck(orderNo);

        assertThat(result.status()).isEqualTo(OrderState.ABNORMAL_REFUNDING);
        assertThat(refunds.findByOrderId(order.getId())).hasSize(1);
    }

    @Test
    void rule16e_statusCheckWithClosedObservationClearsReconcile() {
        OrderEntity order = expiredOrder();
        gateway.script(GatewayScenario.CLOSED, orderNo);

        TransitionResult result = lifecycle.statusCheck(orderNo);

        assertThat(result.status()).isEqualTo(OrderState.EXPIRED);
        assertThat(orders.findById(order.getId()).orElseThrow().isNeedReconcile()).isFalse();
    }

    @Test
    void rule16f_unpaidObservationKeepsReconcile() {
        OrderEntity order = expiredOrder();
        gateway.script(GatewayScenario.UNPAID, orderNo);

        TransitionResult result = lifecycle.statusCheck(orderNo);

        assertThat(result.status()).isEqualTo(OrderState.EXPIRED);
        assertThat(orders.findById(order.getId()).orElseThrow().isNeedReconcile()).isTrue();
    }

    @Test
    void rule6a_expireAfterTimeoutReleasesAndCloses() {
        OrderEntity order = payingOrder(Instant.now().minusSeconds(60));
        gateway.script(GatewayScenario.UNPAID, orderNo);

        TransitionResult result = lifecycle.expire(orderNo);

        assertThat(result.status()).isEqualTo(OrderState.EXPIRED);
        assertThat(inventory.hasOpenReservations(order.getId())).isFalse();
        assertThat(outboxFor(order, TASK_CLOSE_ORDER)).isNotEmpty();
    }

    private OrderEntity payingOrder(Instant paymentTimeoutAt) {
        OrderEntity order = newOrder(OrderState.PAYING, paymentTimeoutAt);
        order = orders.saveAndFlush(order);
        OrderSnapshot snapshot = mapper.toSnapshot(order);
        inventory.reserve(snapshot, snapshot.items());
        return order;
    }

    private OrderEntity expiredOrder() {
        OrderEntity order = newOrder(OrderState.EXPIRED, Instant.now().plusSeconds(300));
        order.setNeedReconcile(true);
        return orders.saveAndFlush(order);
    }

    private OrderEntity newOrder(OrderState status, Instant paymentTimeoutAt) {
        OrderEntity order = OrderFixtures.newPayingOrder(orderNo);
        order.setStoreId(store);
        order.setBasketId("basket-" + orderNo);
        order.setStatus(status);
        order.setChannelTxId("fake-tx-" + orderNo);
        order.setPaymentTimeoutAt(paymentTimeoutAt);
        seedPool("SKU-1");
        seedPool("SKU-2");
        return order;
    }

    private void seedPool(String sku) {
        StoreInventoryEntity pool = new StoreInventoryEntity();
        pool.setStoreId(store);
        pool.setSku(sku);
        pool.setAllocatedQty(10);
        pool.setOnlineHoldQty(0);
        pool.setPosHoldQty(0);
        pool.setSafetyStock(0);
        storeInventory.saveAndFlush(pool);
    }

    private List<OutboxEventEntity> outboxFor(OrderEntity order, String taskType) {
        return outbox.findByAggregateTypeAndAggregateId(
                        ORDER_AGGREGATE, Long.toString(order.getId()))
                .stream()
                .filter(row -> taskType.equals(row.getTaskType()))
                .toList();
    }

    private static AuthPrincipal cashier() {
        return new AuthPrincipal("M001", null, "T01", Set.of("order:cancel"), false);
    }

    private static AuthPrincipal manager() {
        return new AuthPrincipal("M001", null, "T01", Set.of("order:force-close"), true);
    }
}
