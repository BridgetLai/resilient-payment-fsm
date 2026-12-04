package com.resilientpay.payment.persistence;

import static com.resilientpay.payment.domain.order.OrderState.PAID;
import static com.resilientpay.payment.domain.order.OrderState.PAYING;
import static com.resilientpay.payment.domain.order.OrderState.REFUNDING;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.resilientpay.payment.AbstractIntegrationTest;
import com.resilientpay.payment.persistence.entity.OrderEntity;
import com.resilientpay.payment.persistence.entity.OutboxEventEntity;
import com.resilientpay.payment.persistence.entity.StoreInventoryEntity;
import com.resilientpay.payment.persistence.repository.OrderItemRepository;
import com.resilientpay.payment.persistence.repository.OrderRepository;
import com.resilientpay.payment.persistence.repository.OutboxEventRepository;
import com.resilientpay.payment.persistence.repository.StoreInventoryRepository;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Exercises the native compare-and-swap writes against real MySQL.
 *
 * <p>The test class is transactional so every row it writes is rolled back before the next test
 * class uses the shared container.
 */
@Transactional
class CasRepositoryTest extends AbstractIntegrationTest {

    private static final Instant NOW = Instant.parse("2026-12-03T12:00:00Z");

    @Autowired
    OrderRepository orders;

    @Autowired
    OrderItemRepository orderItems;

    @Autowired
    StoreInventoryRepository storeInventory;

    @Autowired
    OutboxEventRepository outbox;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    PlatformTransactionManager transactions;

    private Fixtures fixtures;

    @BeforeEach
    void setUp() {
        fixtures = new Fixtures(orders);
    }

    @Test
    void staleVersionUpdateAffectsZeroRows() {
        var order = fixtures.persistPayingOrder();
        int updated = orders.casStatus(order.getId(), PAYING, order.getVersion() - 1,
            PAID, false, false, 12800L, "tx-1");
        assertThat(updated).isZero();
    }

    @Test
    void activeBasketUniqueIndexRejectsSecondPayIngOrder() {
        fixtures.persistPayingOrderForBasket("basket-1");
        assertThatThrownBy(() -> fixtures.persistPayingOrderForBasket("basket-1"))
            .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void matchingVersionAppliesStatusAndPaymentFields() {
        var order = fixtures.persistPayingOrder();

        int updated = orders.casStatus(order.getId(), PAYING, order.getVersion(),
                PAID, false, false, 12800L, "tx-1");

        assertThat(updated).isOne();
        assertThat(column("status", order.getId())).isEqualTo("PAID");
        assertThat(numericColumn("paid_amount_minor", order.getId())).isEqualTo(12800L);
        assertThat(column("channel_tx_id", order.getId())).isEqualTo("tx-1");
        assertThat(numericColumn("gateway_closed", order.getId())).isZero();
        assertThat(numericColumn("version", order.getId())).isEqualTo(1L);

        int stale = orders.casStatus(order.getId(), PAYING, order.getVersion(),
                PAID, false, false, 12800L, "tx-1");
        assertThat(stale).isZero();
    }

    @Test
    void nullPaymentFieldsPreserveExistingValues() {
        var order = fixtures.persistPayingOrder();
        orders.casStatus(order.getId(), PAYING, order.getVersion(), PAID, false, false,
                12800L, "tx-1");

        int updated = orders.casStatus(order.getId(), PAID, 1L, REFUNDING, true, true,
                null, null);

        assertThat(updated).isOne();
        assertThat(column("status", order.getId())).isEqualTo("REFUNDING");
        assertThat(numericColumn("paid_amount_minor", order.getId())).isEqualTo(12800L);
        assertThat(column("channel_tx_id", order.getId())).isEqualTo("tx-1");
        assertThat(numericColumn("need_reconcile", order.getId())).isEqualTo(1L);
        assertThat(numericColumn("gateway_closed", order.getId())).isEqualTo(1L);
        assertThat(numericColumn("version", order.getId())).isEqualTo(2L);
    }

    @Test
    void refundDeductsQuantityAndAmountOnlyWithinRemainingLimits() {
        var order = fixtures.persistPayingOrder();
        var first = order.getItems().get(0);
        var second = order.getItems().get(1);

        int updated = orderItems.casRefund(first.getId(), 1, 4800L, first.getVersion());

        assertThat(updated).isOne();
        assertThat(itemNumeric("refundable_qty", first.getId())).isZero();
        assertThat(itemNumeric("refundable_amount_minor", first.getId())).isZero();
        assertThat(itemNumeric("version", first.getId())).isEqualTo(1L);

        int stale = orderItems.casRefund(first.getId(), 1, 4800L, first.getVersion());
        assertThat(stale).isZero();

        int overQty = orderItems.casRefund(second.getId(), 3, 8000L, second.getVersion());
        assertThat(overQty).isZero();
        int overAmount = orderItems.casRefund(second.getId(), 2, 8001L, second.getVersion());
        assertThat(overAmount).isZero();
    }

    @Test
    void reserveConsumeAndReleaseFollowAvailabilityAndHold() {
        StoreInventoryEntity pool = new StoreInventoryEntity();
        pool.setStoreId("S-CAS");
        pool.setSku("SKU-CAS");
        pool.setAllocatedQty(10);
        pool.setOnlineHoldQty(2);
        pool.setPosHoldQty(0);
        pool.setSafetyStock(0);
        storeInventory.saveAndFlush(pool);

        assertThat(storeInventory.casReserve("S-CAS", "SKU-CAS", 8)).isOne();
        assertThat(inventoryNumeric("pos_hold_qty")).isEqualTo(8L);
        assertThat(inventoryNumeric("version")).isEqualTo(1L);
        assertThat(storeInventory.casReserve("S-CAS", "SKU-CAS", 1)).isZero();

        assertThat(storeInventory.casConsumeOrRelease("S-CAS", "SKU-CAS", 3, true)).isOne();
        assertThat(inventoryNumeric("allocated_qty")).isEqualTo(7L);
        assertThat(inventoryNumeric("pos_hold_qty")).isEqualTo(5L);

        assertThat(storeInventory.casConsumeOrRelease("S-CAS", "SKU-CAS", 5, false)).isOne();
        assertThat(inventoryNumeric("allocated_qty")).isEqualTo(7L);
        assertThat(inventoryNumeric("pos_hold_qty")).isZero();

        assertThat(storeInventory.casConsumeOrRelease("S-CAS", "SKU-CAS", 1, false)).isZero();
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    @Test
    void repositoryRereadAfterConcurrentCasSeesWinningState() {
        String orderNo = "CAS-REREAD-" + UUID.randomUUID();
        try {
            TransactionTemplate setup = new TransactionTemplate(transactions);
            Long orderId = setup.execute(
                    status -> orders.saveAndFlush(OrderFixtures.newPayingOrder(orderNo)).getId());

            TransactionTemplate readCommitted = new TransactionTemplate(transactions);
            readCommitted.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
            TransactionTemplate competing = new TransactionTemplate(transactions);
            competing.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            competing.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);

            readCommitted.executeWithoutResult(status -> {
                var loaded = orders.findByOrderNo(orderNo).orElseThrow();
                assertThat(loaded.getStatus()).isEqualTo(PAYING);
                assertThat(loaded.getVersion()).isZero();

                competing.executeWithoutResult(inner -> orders.casStatus(
                        orderId, PAYING, 0L, PAID, false, false, 12800L, "tx-winner"));

                int lost = orders.casStatus(
                        orderId, PAYING, 0L, PAID, false, false, 12800L, "tx-loser");
                assertThat(lost).isZero();

                var reread = orders.findByOrderNo(orderNo).orElseThrow();
                assertThat(reread.getStatus()).isEqualTo(PAID);
                assertThat(reread.getVersion()).isEqualTo(1L);
            });
        } finally {
            jdbc.update(
                    "DELETE FROM t_order_item WHERE order_id = "
                            + "(SELECT id FROM t_order WHERE order_no = ?)",
                    orderNo);
            jdbc.update("DELETE FROM t_order WHERE order_no = ?", orderNo);
        }
    }

    @Test
    void markSentIsGuardedByVersionAndPendingStatus() {
        var event = new OutboxEventEntity();
        event.setAggregateType("ORDER");
        event.setAggregateId("424242");
        event.setTaskType("REFUND");
        event.setPayload("{\"orderNo\":\"A1\"}");
        event.setStatus("PENDING");
        event.setRetryCount(0);
        event.setNextRetryAt(NOW);
        var saved = outbox.saveAndFlush(event);

        assertThat(outbox.markSent(saved.getId(), saved.getVersion())).isOne();
        assertThat(outboxColumn("status", saved.getId())).isEqualTo("SENT");
        assertThat(outboxNumeric("version", saved.getId())).isEqualTo(1L);

        assertThat(outbox.markSent(saved.getId(), saved.getVersion())).isZero();
        assertThat(outbox.markSent(saved.getId(), 1L)).isZero();
    }

    private Object column(String name, long orderId) {
        return jdbc.queryForObject(
                "SELECT " + name + " FROM t_order WHERE id = ?", Object.class, orderId);
    }

    private long numericColumn(String name, long orderId) {
        return ((Number) column(name, orderId)).longValue();
    }

    private long itemNumeric(String name, long itemId) {
        return ((Number) jdbc.queryForObject(
                "SELECT " + name + " FROM t_order_item WHERE id = ?", Object.class, itemId))
                .longValue();
    }

    private long inventoryNumeric(String name) {
        return ((Number) jdbc.queryForObject(
                "SELECT " + name + " FROM t_store_inventory WHERE store_id = ? AND sku = ?",
                Object.class, "S-CAS", "SKU-CAS")).longValue();
    }

    private Object outboxColumn(String name, long id) {
        return jdbc.queryForObject(
                "SELECT " + name + " FROM t_gateway_outbox WHERE id = ?", Object.class, id);
    }

    private long outboxNumeric(String name, long id) {
        return ((Number) outboxColumn(name, id)).longValue();
    }

    /** Persists fixtures with unique business keys inside the test transaction. */
    static final class Fixtures {

        private final OrderRepository orders;
        private int sequence;

        Fixtures(OrderRepository orders) {
            this.orders = orders;
        }

        OrderEntity persistPayingOrder() {
            return orders.saveAndFlush(
                    OrderFixtures.newPayingOrder("CAS-" + (++sequence)));
        }

        OrderEntity persistPayingOrderForBasket(String basketId) {
            var order = OrderFixtures.newPayingOrder("CAS-" + (++sequence));
            order.setBasketId(basketId);
            return orders.saveAndFlush(order);
        }
    }
}
