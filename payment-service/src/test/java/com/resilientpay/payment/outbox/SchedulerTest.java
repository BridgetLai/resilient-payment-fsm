package com.resilientpay.payment.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import com.resilientpay.payment.AbstractIntegrationTest;
import com.resilientpay.payment.domain.order.ObservationStatus;
import com.resilientpay.payment.domain.order.OrderState;
import com.resilientpay.payment.gateway.FakePaymentGateway;
import com.resilientpay.payment.persistence.OrderFixtures;
import com.resilientpay.payment.persistence.entity.InventoryReservationEntity;
import com.resilientpay.payment.persistence.entity.OrderEntity;
import com.resilientpay.payment.persistence.entity.StoreInventoryEntity;
import com.resilientpay.payment.persistence.repository.InventoryReservationRepository;
import com.resilientpay.payment.persistence.repository.OrderRepository;
import com.resilientpay.payment.persistence.repository.StoreInventoryRepository;
import com.resilientpay.payment.service.DuplicatePaymentReconciler;
import com.resilientpay.payment.service.InventoryService;
import com.resilientpay.payment.service.ReservationReaper;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Verifies stale-payment scanning, orphan-reservation cleanup, and basket-level duplicate-payment
 * detection.
 *
 * <p>Every order is seeded through repositories and the clock is fixed, so no test waits on
 * wall-clock time.
 */
class SchedulerTest extends AbstractIntegrationTest {

    private static final Instant NOW = Instant.parse("2026-12-05T10:00:00Z");
    private static final long ORDER_AMOUNT_MINOR = 12800L;
    private static final String STORE_ID = "S001";

    @Autowired StalePaymentScanner scanner;

    @Autowired ReservationReaper reaper;

    @Autowired DuplicatePaymentReconciler reconciler;

    @Autowired InventoryService inventory;

    @Autowired OrderRepository orders;

    @Autowired InventoryReservationRepository reservations;

    @Autowired StoreInventoryRepository storeInventory;

    @Autowired FakePaymentGateway gateway;

    @Autowired OutboxTestAlertSink alerts;

    @Autowired JdbcTemplate jdbc;

    @BeforeEach
    void resetFixtures() {
        jdbc.update("DELETE FROM t_gateway_outbox");
        jdbc.update("DELETE FROM t_inventory_command");
        jdbc.update("DELETE FROM t_refund_order");
        jdbc.update("DELETE FROM t_inventory_reservation");
        jdbc.update("DELETE FROM t_order_item");
        jdbc.update("DELETE FROM t_order");
        gateway.reset();
        alerts.clear();
    }

    @Test
    void stalePayingOrderExpiresWhenGatewaySaysUnpaid() {
        // Given
        OrderEntity order = seedOrder("A1", OrderState.PAYING, NOW.minusSeconds(60));
        gateway.script(ObservationStatus.UNPAID, order.getOrderNo());

        // When
        scanner.scan();

        // Then
        assertThat(reload(order).getStatus()).isEqualTo(OrderState.EXPIRED);
        assertThat(gateway.queryCalls()).isGreaterThanOrEqualTo(1);
    }

    @Test
    void stalePayingOrderIsIgnoredBeforeItsTimeout() {
        // Given
        OrderEntity order = seedOrder("A1", OrderState.PAYING, NOW.plusSeconds(60));

        // When
        scanner.scan();

        // Then
        assertThat(reload(order).getStatus()).isEqualTo(OrderState.PAYING);
        assertThat(gateway.queryCalls()).isZero();
    }

    @Test
    void stalePayingOrderWithUnreachableGatewayExpiresWithReconcile() {
        // Given
        OrderEntity order = seedOrder("A1", OrderState.PAYING, NOW.minusSeconds(60));
        gateway.script(ObservationStatus.UNREACHABLE, order.getOrderNo());

        // When
        scanner.scan();

        // Then
        OrderEntity reloaded = reload(order);
        assertThat(reloaded.getStatus()).isEqualTo(OrderState.EXPIRED);
        assertThat(reloaded.isNeedReconcile()).isTrue();
    }

    @Test
    void reaperReleasesOnlyOrphanReservations() {
        // Given
        OrderEntity terminal = seedOrder("A1", OrderState.CLOSED, NOW.minusSeconds(60));
        OrderEntity active = seedOrder("A2", OrderState.PAYING, NOW.plusSeconds(60));
        seedStorePool(terminal);
        seedStorePool(active);
        seedReservation(terminal);
        seedReservation(active);

        // When
        reaper.reap();

        // Then
        assertThat(inventory.hasOpenReservations(terminal.getId())).isFalse();
        assertThat(inventory.hasOpenReservations(active.getId())).isTrue();
    }

    @Test
    void duplicatePaymentReconcilerAlertsOncePerBasket() {
        // Given
        seedOrder("A1", OrderState.PAID, NOW.minusSeconds(60), "basket-1");
        seedOrder("A2", OrderState.PAID, NOW.minusSeconds(60), "basket-1");

        // When
        reconciler.scan();

        // Then
        assertThat(alerts.codes()).containsExactly("DUPLICATE_PAYMENT_BASKET");
    }

    @Test
    void p0_2_duplicatePaymentReconcilerDoesNotAlertAcrossMerchants() {
        // Given
        OrderEntity first =
                seedOrder("A1", OrderState.PAID, NOW.minusSeconds(60), "basket-1");
        first.setMerchantId("TENANT-A");
        orders.saveAndFlush(first);
        OrderEntity second =
                seedOrder("A2", OrderState.PAID, NOW.minusSeconds(60), "basket-1");
        second.setMerchantId("TENANT-B");
        orders.saveAndFlush(second);

        // When
        reconciler.scan();

        // Then
        assertThat(alerts.codes()).isEmpty();
    }

    @Test
    void duplicatePaymentReconcilerIgnoresOnePaidOrderPerBasket() {
        // Given
        seedOrder("A1", OrderState.PAID, NOW.minusSeconds(60), "basket-1");
        seedOrder("A2", OrderState.PAID, NOW.minusSeconds(60), "basket-2");

        // When
        reconciler.scan();

        // Then
        assertThat(alerts.codes()).isEmpty();
    }

    private OrderEntity seedOrder(String orderNo, OrderState state, Instant timeout) {
        return seedOrder(orderNo, state, timeout, "basket-" + orderNo);
    }

    private OrderEntity seedOrder(
            String orderNo, OrderState state, Instant timeout, String basketId) {
        OrderEntity order = OrderFixtures.newPayingOrder(orderNo);
        order.setStoreId(STORE_ID);
        order.setBasketId(basketId);
        order.setStatus(state);
        order.setPaymentTimeoutAt(timeout);
        order.setChannelTxId("tx-" + orderNo);
        if (state != OrderState.PAYING
                && state != OrderState.PAY_FAILED
                && state != OrderState.CLOSED
                && state != OrderState.EXPIRED
                && state != OrderState.FORCE_CLOSED) {
            order.setPaidAmountMinor(ORDER_AMOUNT_MINOR);
        }
        return orders.saveAndFlush(order);
    }

    private void seedStorePool(OrderEntity order) {
        StoreInventoryEntity pool =
                storeInventory
                        .findByStoreIdAndSku(STORE_ID, order.getItems().get(0).getSku())
                        .orElseGet(StoreInventoryEntity::new);
        boolean fresh = pool.getId() == null;
        pool.setStoreId(STORE_ID);
        pool.setSku(order.getItems().get(0).getSku());
        pool.setAllocatedQty(fresh ? 10 : pool.getAllocatedQty() + 10);
        pool.setOnlineHoldQty(0);
        pool.setPosHoldQty(
                (fresh ? 0 : pool.getPosHoldQty()) + order.getItems().get(0).getQty());
        pool.setSafetyStock(0);
        storeInventory.saveAndFlush(pool);
    }

    private void seedReservation(OrderEntity order) {
        InventoryReservationEntity reservation = new InventoryReservationEntity();
        reservation.setOrder(order);
        reservation.setItem(order.getItems().get(0));
        reservation.setSku(order.getItems().get(0).getSku());
        reservation.setQuantity(order.getItems().get(0).getQty());
        reservation.setStatus(InventoryService.STATUS_RESERVED);
        reservation.setShortfallQty(0);
        reservations.saveAndFlush(reservation);
    }

    private OrderEntity reload(OrderEntity order) {
        return orders.findById(order.getId()).orElseThrow();
    }

    /** Fixed clock and shared alert capture for deterministic scans. */
    @TestConfiguration
    static class SchedulerTestConfiguration {

        @Bean
        @Primary
        Clock fixedClock() {
            return Clock.fixed(NOW, ZoneOffset.UTC);
        }

        @Bean
        @Primary
        OutboxTestAlertSink outboxTestAlertSink() {
            return new OutboxTestAlertSink();
        }
    }
}
