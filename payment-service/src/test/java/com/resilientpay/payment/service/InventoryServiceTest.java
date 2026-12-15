package com.resilientpay.payment.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.resilientpay.payment.AbstractIntegrationTest;
import com.resilientpay.payment.domain.order.OrderItemSnapshot;
import com.resilientpay.payment.domain.order.OrderSnapshot;
import com.resilientpay.payment.domain.order.OrderState;
import com.resilientpay.payment.persistence.entity.AuditLogEntity;
import com.resilientpay.payment.persistence.entity.InventoryCommandEntity;
import com.resilientpay.payment.persistence.entity.OrderEntity;
import com.resilientpay.payment.persistence.entity.OrderItemEntity;
import com.resilientpay.payment.persistence.entity.StoreInventoryEntity;
import com.resilientpay.payment.persistence.repository.AuditLogRepository;
import com.resilientpay.payment.persistence.repository.InventoryCommandRepository;
import com.resilientpay.payment.persistence.repository.OrderItemRepository;
import com.resilientpay.payment.persistence.repository.OrderRepository;
import com.resilientpay.payment.persistence.repository.StoreInventoryRepository;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;

/**
 * Exercises the local store-pool reservation lifecycle against real MySQL.
 *
 * <p>The class is transactional so every row it writes is rolled back before the next test class
 * uses the shared container. Business keys are unique per test run to keep retries safe even if a
 * previous run left committed rows behind.
 */
@Transactional
class InventoryServiceTest extends AbstractIntegrationTest {

    private static final Instant PAYMENT_TIMEOUT = Instant.parse("2026-12-03T12:05:00Z");

    @Autowired
    InventoryService inventory;

    @Autowired
    OrderRepository orders;

    @Autowired
    OrderItemRepository orderItems;

    @Autowired
    StoreInventoryRepository storeInventory;

    @Autowired
    InventoryCommandRepository commands;

    @Autowired
    AuditLogRepository audits;

    private Fixtures fixtures;

    @BeforeEach
    void setUp() {
        fixtures = new Fixtures(inventory, orders, orderItems, storeInventory, commands, audits);
    }

    @Test
    void reserveDecrementsPosHoldAndCreatesReservation() {
        fixtures.storePool("S001", "SKU-1", 10, 0, 0);

        var result = inventory.reserve(fixtures.order("S001"), fixtures.items("SKU-1", 2));

        assertThat(result.reserved()).isTrue();
        assertThat(result.shortfallQty()).isZero();
        assertThat(result.reservationIds()).hasSize(1);
        assertThat(fixtures.pool("S001", "SKU-1").posHoldQty()).isEqualTo(2);
    }

    @Test
    void onlineHoldShortfallIsRecordedUnderPhysicalPriority() {
        fixtures.storePool("S001", "SKU-1", 1, 1, 0);

        var result = inventory.reserve(fixtures.order("S001"), fixtures.items("SKU-1", 1));

        assertThat(result.reserved()).isTrue();
        assertThat(result.shortfallQty()).isEqualTo(1);
        assertThat(fixtures.shortfalls("S001")).hasSize(1);
        assertThat(fixtures.pool("S001", "SKU-1").posHoldQty()).isEqualTo(1);
    }

    @Test
    void reserveFailsWhenAnotherPosHoldCausesTheShortfall() {
        fixtures.storePool("S001", "SKU-1", 2, 0, 0);
        // Occupy one physical unit so the remaining allocation covers only one of the two sold.
        inventory.reserve(fixtures.order("S001"), fixtures.items("SKU-1", 1));

        var result = inventory.reserve(fixtures.order("S001"), fixtures.items("SKU-1", 2));

        assertThat(result.reserved()).isFalse();
        assertThat(result.reservationIds()).isEmpty();
        assertThat(fixtures.pool("S001", "SKU-1").posHoldQty()).isEqualTo(1);
    }

    @Test
    void safetyStockIsWithheldFromOnlineAvailabilityNotFromPos() {
        fixtures.storePool("S001", "SKU-1", 5, 0, 3);

        var result = inventory.reserve(fixtures.order("S001"), fixtures.items("SKU-1", 5));

        assertThat(result.reserved()).isTrue();
        assertThat(fixtures.pool("S001", "SKU-1").posHoldQty()).isEqualTo(5);
    }

    @Test
    void releaseIsIdempotent() {
        var order = fixtures.reservedOrder("S001", "SKU-1", 2);

        inventory.release(order.id());
        inventory.release(order.id());

        assertThat(inventory.hasOpenReservations(order.id())).isFalse();
        assertThat(fixtures.pool("S001", "SKU-1").posHoldQty()).isZero();
    }

    @Test
    void releaseTransitionsEveryReservationOfTheOrder() {
        fixtures.storePool("S001", "SKU-1", 5, 0, 0);
        fixtures.storePool("S001", "SKU-2", 5, 0, 0);
        OrderSnapshot order = fixtures.order("S001");

        var result =
                inventory.reserve(order, fixtures.twoItems("SKU-1", 2, "SKU-2", 1));

        assertThat(result.reservationIds()).hasSize(2);
        inventory.release(order.id());
        assertThat(inventory.hasOpenReservations(order.id())).isFalse();
        assertThat(fixtures.pool("S001", "SKU-1").posHoldQty()).isZero();
        assertThat(fixtures.pool("S001", "SKU-2").posHoldQty()).isZero();
    }

    @Test
    void consumeMarksReservationConsumedAndWritesCommands() {
        var order = fixtures.reservedOrder("S001", "SKU-1", 2);

        inventory.consume(order.id());

        assertThat(inventory.hasOpenReservations(order.id())).isFalse();
        assertThat(fixtures.pool("S001", "SKU-1").allocatedQty()).isZero();
        assertThat(fixtures.pool("S001", "SKU-1").posHoldQty()).isZero();
        assertThat(fixtures.commandTypes(order.id())).containsExactly("RESERVE", "CONSUME");
    }

    /** Builds persisted orders, items, and store pools with unique business keys. */
    static final class Fixtures {

        private final InventoryService inventory;
        private final OrderRepository orders;
        private final OrderItemRepository orderItems;
        private final StoreInventoryRepository storeInventory;
        private final InventoryCommandRepository commandRepository;
        private final AuditLogRepository audits;
        private long lastOrderId;

        Fixtures(
                InventoryService inventory,
                OrderRepository orders,
                OrderItemRepository orderItems,
                StoreInventoryRepository storeInventory,
                InventoryCommandRepository commandRepository,
                AuditLogRepository audits) {
            this.inventory = inventory;
            this.orders = orders;
            this.orderItems = orderItems;
            this.storeInventory = storeInventory;
            this.commandRepository = commandRepository;
            this.audits = audits;
        }

        void storePool(String storeId, String sku, int allocated, int onlineHold, int safety) {
            StoreInventoryEntity pool =
                    storeInventory
                            .findByStoreIdAndSku(storeId, sku)
                            .orElseGet(StoreInventoryEntity::new);
            pool.setStoreId(storeId);
            pool.setSku(sku);
            pool.setAllocatedQty(allocated);
            pool.setOnlineHoldQty(onlineHold);
            pool.setPosHoldQty(0);
            pool.setSafetyStock(safety);
            storeInventory.saveAndFlush(pool);
        }

        PoolView pool(String storeId, String sku) {
            StoreInventoryEntity pool =
                    storeInventory.findByStoreIdAndSku(storeId, sku).orElseThrow();
            return new PoolView(
                    pool.getAllocatedQty(),
                    pool.getOnlineHoldQty(),
                    pool.getPosHoldQty(),
                    pool.getSafetyStock());
        }

        OrderSnapshot order(String storeId) {
            String orderNo = "INV-" + UUID.randomUUID();
            OrderEntity entity = new OrderEntity();
            entity.setOrderNo(orderNo);
            entity.setMerchantId("M001");
            entity.setChannelMerchantId("M001");
            entity.setStoreId(storeId);
            entity.setTerminalId("T01");
            entity.setBasketId("basket-" + orderNo);
            entity.setCurrency("CNY");
            entity.setOrderAmountMinor(100L);
            entity.setStatus(OrderState.PAYING);
            entity.setPaymentTimeoutAt(PAYMENT_TIMEOUT);
            entity.setNeedReconcile(false);
            entity.setGatewayClosed(false);
            entity = orders.saveAndFlush(entity);
            lastOrderId = entity.getId();
            return new OrderSnapshot(
                    entity.getId(),
                    entity.getOrderNo(),
                    entity.getMerchantId(),
                    entity.getChannel(),
                    entity.getStoreId(),
                    entity.getTerminalId(),
                    entity.getBasketId(),
                    entity.getCurrency(),
                    entity.getOrderAmountMinor(),
                    null,
                    null,
                    OrderState.PAYING,
                    0L,
                    false,
                    false,
                    PAYMENT_TIMEOUT,
                    null,
                    List.of(),
                    List.of(),
                    "M001",
                    com.resilientpay.payment.domain.order.TerminalType.POS,
                    com.resilientpay.payment.domain.order.OrderLineMode.SKU_LINES,
                    null);
        }

        List<OrderItemSnapshot> items(String sku, int qty) {
            return List.of(persistItem(sku, qty));
        }

        List<OrderItemSnapshot> twoItems(
                String firstSku, int firstQty, String secondSku, int secondQty) {
            return List.of(persistItem(firstSku, firstQty), persistItem(secondSku, secondQty));
        }

        private OrderItemSnapshot persistItem(String sku, int qty) {
            OrderEntity order = orders.findById(lastOrderId).orElseThrow();
            OrderItemEntity item = new OrderItemEntity();
            item.setOrder(order);
            item.setSku(sku);
            item.setQty(qty);
            item.setUnitPriceMinor(100L);
            item.setRefundableQty(qty);
            item.setRefundableAmountMinor(100L * qty);
            item = orderItems.saveAndFlush(item);
            return new OrderItemSnapshot(
                    item.getId(),
                    item.getSku(),
                    item.getQty(),
                    item.getUnitPriceMinor(),
                    item.getRefundableQty(),
                    item.getRefundableAmountMinor(),
                    item.getVersion());
        }

        OrderSnapshot reservedOrder(String storeId, String sku, int qty) {
            storePool(storeId, sku, qty, 0, 0);
            OrderSnapshot order = order(storeId);
            var result = inventory.reserve(order, items(sku, qty));
            assertThat(result.reserved()).isTrue();
            return order;
        }

        List<AuditLogEntity> shortfalls(String storeId) {
            return audits.findByAggregateTypeAndAggregateIdOrderByIdAsc(
                            InventoryService.STORE_AGGREGATE_TYPE, storeId)
                    .stream()
                    .filter(row -> InventoryService.EVENT_ONLINE_ALLOCATION_SHORTFALL.equals(
                            row.getEventType()))
                    .toList();
        }

        List<String> commandTypes(long orderId) {
            List<String> types = new ArrayList<>();
            for (InventoryCommandEntity command : commandRepository.findByOrderId(orderId)) {
                types.add(command.getCommandType());
            }
            return types;
        }
    }

    /** Snapshot of the store pool used by assertions. */
    record PoolView(int allocatedQty, int onlineHoldQty, int posHoldQty, int safetyStock) {}
}
