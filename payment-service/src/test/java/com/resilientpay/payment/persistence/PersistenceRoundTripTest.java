package com.resilientpay.payment.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import com.resilientpay.payment.AbstractIntegrationTest;
import com.resilientpay.payment.domain.order.OrderState;
import com.resilientpay.payment.domain.refund.RefundStatus;
import com.resilientpay.payment.persistence.entity.AuditLogEntity;
import com.resilientpay.payment.persistence.entity.InventoryCommandEntity;
import com.resilientpay.payment.persistence.entity.InventoryReservationEntity;
import com.resilientpay.payment.persistence.entity.OutboxEventEntity;
import com.resilientpay.payment.persistence.entity.RefundOrderEntity;
import com.resilientpay.payment.persistence.entity.StoreInventoryEntity;
import com.resilientpay.payment.persistence.entity.WebhookCallbackEntity;
import com.resilientpay.payment.persistence.mapper.OrderMapper;
import com.resilientpay.payment.persistence.mapper.OutboxMapper;
import com.resilientpay.payment.persistence.mapper.RefundMapper;
import com.resilientpay.payment.persistence.repository.AuditLogRepository;
import com.resilientpay.payment.persistence.repository.InventoryCommandRepository;
import com.resilientpay.payment.persistence.repository.InventoryReservationRepository;
import com.resilientpay.payment.persistence.repository.OrderItemRepository;
import com.resilientpay.payment.persistence.repository.OrderRepository;
import com.resilientpay.payment.persistence.repository.OutboxEventRepository;
import com.resilientpay.payment.persistence.repository.RefundOrderRepository;
import com.resilientpay.payment.persistence.repository.StoreInventoryRepository;
import com.resilientpay.payment.persistence.repository.WebhookCallbackRepository;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;

/**
 * Round-trips every persisted table through its entity, mapper, and read repository.
 *
 * <p>The test is transactional so the shared MySQL container is left unchanged for other test
 * classes.
 */
@Transactional
class PersistenceRoundTripTest extends AbstractIntegrationTest {

    private static final Instant NOW = Instant.parse("2026-12-03T12:00:00Z");

    @Autowired
    OrderRepository orders;

    @Autowired
    OrderItemRepository orderItems;

    @Autowired
    RefundOrderRepository refunds;

    @Autowired
    OutboxEventRepository outbox;

    @Autowired
    AuditLogRepository audits;

    @Autowired
    WebhookCallbackRepository webhooks;

    @Autowired
    StoreInventoryRepository storeInventory;

    @Autowired
    InventoryReservationRepository reservations;

    @Autowired
    InventoryCommandRepository inventoryCommands;

    @Autowired
    OrderMapper mapper;

    @Autowired
    RefundMapper refundMapper;

    @Autowired
    OutboxMapper outboxMapper;

    @Test
    void orderAndItemsRoundTrip() {
        var entity = orders.save(OrderFixtures.newPayingOrder("S001-T01-1"));

        var snapshot = mapper.toSnapshot(entity);

        assertThat(snapshot.orderNo()).isEqualTo("S001-T01-1");
        assertThat(snapshot.items()).hasSize(2);
        assertThat(snapshot.status()).isEqualTo(OrderState.PAYING);
        assertThat(snapshot.basketId()).isEqualTo("basket-S001-T01-1");
        assertThat(orders.findByOrderNo("S001-T01-1")).isPresent();
        assertThat(orderItems.findByOrderId(entity.getId())).hasSize(2);
    }

    @Test
    void orderAndRefundRoundTrip() {
        var order = OrderFixtures.newPayingOrder("S001-T01-2");
        order.setStatus(OrderState.REFUNDING);
        var refund = new RefundOrderEntity();
        refund.setRefundId("RF-S001-T01-2");
        refund.setAmountMinor(4800L);
        refund.setSettledAmountMinor(null);
        refund.setRefundedQty(1);
        refund.setStatus(RefundStatus.IN_FLIGHT);
        order.addRefund(refund);

        var saved = orders.save(order);
        var found = refunds.findByRefundId("RF-S001-T01-2").orElseThrow();

        assertThat(refundMapper.toSnapshot(found).amountMinor()).isEqualTo(4800L);
        assertThat(refundMapper.toSnapshot(found).status()).isEqualTo(RefundStatus.IN_FLIGHT);
        assertThat(refunds.findByOrderId(saved.getId())).hasSize(1);
        assertThat(mapper.toSnapshot(saved).refunds()).hasSize(1);
    }

    @Test
    void auditAndWebhookRowsReadBack() {
        var audit = new AuditLogEntity();
        audit.setAggregateType("ORDER");
        audit.setAggregateId("424242");
        audit.setEventType("PAY_SUCCESS");
        audit.setFromState("PAYING");
        audit.setToState("PAID");
        audit.setOutcome("APPLIED");
        audit.setActor("cashier");
        audit.setDetail("{\"tx\":\"tx-1\"}");
        audits.save(audit);

        assertThat(audits.findByOrderId(424242L)).hasSize(1);
        assertThat(audits.countByOrderAndEvent(424242L, "PAY_SUCCESS")).isEqualTo(1);

        var callback = new WebhookCallbackEntity();
        callback.setCallbackId("CB-T7-1");
        callback.setSource("JD_PAY");
        callback.setEventType("PAY_SUCCESS");
        callback.setVerificationResult("VALID");
        callback.setProcessingOutcome("MATCHED");
        callback.setRawPayload("{\"orderNo\":\"A1\"}");
        callback.setReplayMarker(false);
        webhooks.save(callback);

        var found = webhooks.findByCallbackId("CB-T7-1").orElseThrow();
        assertThat(found.isReplayMarker()).isFalse();
        assertThat(found.getRawPayload()).contains("orderNo");
    }

    @Test
    void outboxDueRowsAreFound() {
        var event = new OutboxEventEntity();
        event.setAggregateType("ORDER");
        event.setAggregateId("424242");
        event.setTaskType("REFUND");
        event.setPayload("{\"orderNo\":\"A1\"}");
        event.setStatus("PENDING");
        event.setRetryCount(0);
        event.setNextRetryAt(NOW.minusSeconds(1));
        var saved = outbox.save(event);

        var due = outbox.findByStatusAndNextRetryAtLessThanEqual("PENDING", NOW);

        assertThat(due).extracting(OutboxEventEntity::getId).contains(saved.getId());
        assertThat(outboxMapper.toSnapshot(saved).taskType()).isEqualTo("REFUND");
        assertThat(outboxMapper.toSnapshot(saved).payload()).isEqualTo("{\"orderNo\":\"A1\"}");
    }

    @Test
    void inventoryPoolReservationAndCommandReadBack() {
        var pool = new StoreInventoryEntity();
        pool.setStoreId("S900");
        pool.setSku("SKU-9");
        pool.setAllocatedQty(10);
        pool.setOnlineHoldQty(0);
        pool.setPosHoldQty(2);
        pool.setSafetyStock(0);
        storeInventory.save(pool);

        var storedPool = storeInventory.findByStoreIdAndSku("S900", "SKU-9").orElseThrow();
        assertThat(storedPool.getPosHoldQty()).isEqualTo(2);

        var order = orders.save(OrderFixtures.newPayingOrder("S001-T01-3"));
        var item = order.getItems().get(0);

        var reservation = new InventoryReservationEntity();
        reservation.setOrder(order);
        reservation.setItem(item);
        reservation.setSku(item.getSku());
        reservation.setQuantity(item.getQty());
        reservation.setStatus("RESERVED");
        reservation.setShortfallQty(0);
        reservations.save(reservation);

        assertThat(reservations.findByOrderId(order.getId())).hasSize(1);
        assertThat(reservations.findByOrderIdAndStatus(order.getId(), "RESERVED")).hasSize(1);
        assertThat(reservations.existsByOrderIdAndStatus(order.getId(), "RESERVED")).isTrue();

        var command = new InventoryCommandEntity();
        command.setOrder(order);
        command.setItemId(item.getId());
        command.setCommandType("RESERVE");
        command.setIdempotencyKey("RESERVE-S001-T01-3-SKU-1");
        command.setStatus("PENDING");
        command.setRetryCount(0);
        command.setNextRetryAt(NOW.minusSeconds(1));
        inventoryCommands.save(command);

        assertThat(inventoryCommands.findByOrderId(order.getId())).hasSize(1);
        assertThat(inventoryCommands.findByStatusAndNextRetryAtLessThanEqual("PENDING", NOW))
                .isNotEmpty();
    }
}
