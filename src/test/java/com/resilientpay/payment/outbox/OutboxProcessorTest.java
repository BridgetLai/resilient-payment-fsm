package com.resilientpay.payment.outbox;

import static com.resilientpay.payment.gateway.GatewayCloseResult.CloseOutcome.ALREADY_PAID;
import static com.resilientpay.payment.gateway.GatewayCloseResult.CloseOutcome.CLOSED;
import static com.resilientpay.payment.gateway.GatewayCloseResult.CloseOutcome.NEEDS_QUERY;
import static com.resilientpay.payment.gateway.GatewayCloseResult.CloseOutcome.NON_RETRYABLE_FAILURE;
import static com.resilientpay.payment.gateway.GatewayCloseResult.CloseOutcome.RETRYABLE_FAILURE;
import static com.resilientpay.payment.gateway.GatewayRefundResult.RefundAcceptance.NON_RETRYABLE_REJECTION;
import static org.assertj.core.api.Assertions.assertThat;

import com.resilientpay.payment.AbstractIntegrationTest;
import com.resilientpay.payment.domain.order.ObservationStatus;
import com.resilientpay.payment.domain.order.OrderState;
import com.resilientpay.payment.domain.refund.RefundStatus;
import com.resilientpay.payment.gateway.FakePaymentGateway;
import com.resilientpay.payment.gateway.GatewayPaymentObservation;
import com.resilientpay.payment.persistence.OrderFixtures;
import com.resilientpay.payment.persistence.entity.InventoryCommandEntity;
import com.resilientpay.payment.persistence.entity.OrderEntity;
import com.resilientpay.payment.persistence.entity.RefundOrderEntity;
import com.resilientpay.payment.persistence.repository.InventoryCommandRepository;
import com.resilientpay.payment.persistence.repository.OrderRepository;
import com.resilientpay.payment.persistence.repository.RefundOrderRepository;
import com.resilientpay.payment.service.OutboxService;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Verifies gateway outbox delivery, retry backoff, task-specific exhaustion, close-order
 * outcomes, and inventory command acknowledgement.
 *
 * <p>Rows are enqueued through {@link OutboxService} and the fake gateway is scripted per test.
 * The clock is fixed so retry times are asserted without waiting.
 */
class OutboxProcessorTest extends AbstractIntegrationTest {

    private static final Instant NOW = Instant.parse("2026-12-05T10:00:00Z");
    private static final String CURRENCY = "CNY";
    private static final long ORDER_AMOUNT_MINOR = 12800L;
    private static final String PENDING = "PENDING";
    private static final String SENT = "SENT";
    private static final String DEAD_LETTER = "DEAD_LETTER";

    @Autowired OutboxService outbox;

    @Autowired AfterCommitDispatcher dispatcher;

    @Autowired OutboxSweeper sweeper;

    @Autowired CloseOrderProcessor closeProcessor;

    @Autowired InventoryCommandProcessor inventoryProcessor;

    @Autowired FakePaymentGateway gateway;

    @Autowired OrderRepository orders;

    @Autowired RefundOrderRepository refunds;

    @Autowired InventoryCommandRepository inventoryCommands;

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
    void afterCommitDispatchMarksAnAcceptedRefundSent() {
        // Given
        OrderEntity order = seedOrder("A1", OrderState.REFUNDING);
        RefundOrderEntity refund = seedRefund(order, "RF-A1");
        long outboxId = enqueueRefund(order, refund, NOW.minusSeconds(1));

        // When
        dispatcher.dispatchAfterCommit(outboxId);

        // Then
        assertThat(outbox.get(outboxId).status()).isEqualTo(SENT);
        assertThat(gateway.refundCalls()).isEqualTo(1);
    }

    @Test
    void afterCommitFailureLeavesTheRowPendingWithoutConsumingARetry() {
        // Given
        OrderEntity order = seedOrder("A1", OrderState.REFUNDING);
        RefundOrderEntity refund = seedRefund(order, "RF-A1");
        gateway.scriptRefund(
                com.resilientpay.payment.gateway.GatewayRefundResult.RefundAcceptance
                        .RETRYABLE_FAILURE);
        long outboxId = enqueueRefund(order, refund, NOW.minusSeconds(1));

        // When
        dispatcher.dispatchAfterCommit(outboxId);

        // Then
        assertThat(outbox.get(outboxId).status()).isEqualTo(PENDING);
        assertThat(outbox.get(outboxId).retryCount()).isZero();
    }

    @Test
    void retryableRefundFailureIncrementsRetryAndBacksOff() {
        // Given
        OrderEntity order = seedOrder("A1", OrderState.REFUNDING);
        RefundOrderEntity refund = seedRefund(order, "RF-A1");
        gateway.scriptRefund(
                com.resilientpay.payment.gateway.GatewayRefundResult.RefundAcceptance
                        .RETRYABLE_FAILURE);
        long outboxId = enqueueRefund(order, refund, NOW.minusSeconds(1));

        // When
        sweeper.sweep();

        // Then
        var row = outbox.get(outboxId);
        assertThat(row.status()).isEqualTo(PENDING);
        assertThat(row.retryCount()).isEqualTo(1);
        assertThat(row.nextRetryAt()).isAfter(NOW);
    }

    @Test
    void nonRetryableRefundRejectionDeadLettersAndGoesManual() {
        // Given
        OrderEntity order = seedOrder("A1", OrderState.REFUNDING);
        RefundOrderEntity refund = seedRefund(order, "RF-A1");
        gateway.scriptRefund(NON_RETRYABLE_REJECTION);
        long outboxId = enqueueRefund(order, refund, NOW.minusSeconds(1));

        // When
        sweeper.sweep();

        // Then
        assertThat(outbox.get(outboxId).status()).isEqualTo(DEAD_LETTER);
        assertThat(reload(order).getStatus()).isEqualTo(OrderState.REFUND_MANUAL_REQUIRED);
        assertThat(alerts.contains("REFUND_REJECTED_NON_RETRYABLE")).isTrue();
    }

    @Test
    void exhaustedRefundDeadLettersAndGoesManual() {
        // Given
        OrderEntity order = seedOrder("A1", OrderState.REFUNDING);
        RefundOrderEntity refund = seedRefund(order, "RF-A1");
        long outboxId = enqueueRefund(order, refund, NOW.minusSeconds(1));
        markRetryCount(outboxId, 6);

        // When
        sweeper.sweep();

        // Then
        assertThat(outbox.get(outboxId).status()).isEqualTo(DEAD_LETTER);
        assertThat(reload(order).getStatus()).isEqualTo(OrderState.REFUND_MANUAL_REQUIRED);
        assertThat(alerts.contains("REFUND_RETRIES_EXHAUSTED")).isTrue();
    }

    @Test
    void exhaustedStatusCheckOnPayingOrderExpiresWithReconcile() {
        // Given
        OrderEntity order = seedOrder("A1", OrderState.PAYING);
        long outboxId = enqueueStatusCheck(order, NOW.minusSeconds(1));
        markRetryCount(outboxId, 6);

        // When
        sweeper.sweep();

        // Then
        assertThat(outbox.get(outboxId).status()).isEqualTo(DEAD_LETTER);
        OrderEntity reloaded = reload(order);
        assertThat(reloaded.getStatus()).isEqualTo(OrderState.EXPIRED);
        assertThat(reloaded.isNeedReconcile()).isTrue();
        assertThat(alerts.contains("STATUS_CHECK_EXHAUSTED_PAYING")).isTrue();
    }

    @Test
    void exhaustedStatusCheckOnTerminalOrderKeepsStateAndSetsReconcile() {
        // Given
        OrderEntity order = seedOrder("A1", OrderState.EXPIRED);
        long outboxId = enqueueStatusCheck(order, NOW.minusSeconds(1));
        markRetryCount(outboxId, 6);

        // When
        sweeper.sweep();

        // Then
        assertThat(outbox.get(outboxId).status()).isEqualTo(DEAD_LETTER);
        OrderEntity reloaded = reload(order);
        assertThat(reloaded.getStatus()).isEqualTo(OrderState.EXPIRED);
        assertThat(reloaded.isNeedReconcile()).isTrue();
        assertThat(alerts.contains("STATUS_CHECK_EXHAUSTED_KEEP_STATE")).isTrue();
    }

    @Test
    void exhaustedCloseOrderSetsReconcileQueuesStatusCheckAndAlerts() {
        // Given
        OrderEntity order = seedOrder("A1", OrderState.EXPIRED);
        long outboxId = enqueueClose(order, NOW.minusSeconds(1));
        markRetryCount(outboxId, 6);

        // When
        sweeper.sweep();

        // Then
        assertThat(outbox.get(outboxId).status()).isEqualTo(DEAD_LETTER);
        assertThat(reload(order).isNeedReconcile()).isTrue();
        assertThat(alerts.contains("CLOSE_ORDER_EXHAUSTED")).isTrue();
        assertThat(
                        jdbc.queryForObject(
                                "SELECT COUNT(*) FROM t_gateway_outbox "
                                        + "WHERE aggregate_id = ? AND task_type = 'STATUS_CHECK'",
                                Integer.class,
                                order.getId().toString()))
                .isEqualTo(1);
    }

    @Test
    void closeConfirmedUnpaidMarksGatewayClosedAndDelivered() {
        // Given
        OrderEntity order = seedOrder("A1", OrderState.EXPIRED);
        gateway.scriptClose(CLOSED);
        long outboxId = enqueueClose(order, NOW.minusSeconds(1));

        // When
        OutboxDeliveryOutcome outcome = closeProcessor.process(outbox.getEntity(outboxId));

        // Then
        assertThat(outcome).isEqualTo(OutboxDeliveryOutcome.DELIVERED);
        assertThat(reload(order).isGatewayClosed()).isTrue();
    }

    @Test
    void closeAlreadyPaidFeedsPaySuccessAndStartsAbnormalRefund() {
        // Given
        OrderEntity order = seedOrder("A1", OrderState.CLOSED);
        gateway.scriptClose(ALREADY_PAID, paidObservation(order));
        long outboxId = enqueueClose(order, NOW.minusSeconds(1));

        // When
        OutboxDeliveryOutcome outcome = closeProcessor.process(outbox.getEntity(outboxId));

        // Then
        assertThat(outcome).isEqualTo(OutboxDeliveryOutcome.DELIVERED);
        assertThat(reload(order).getStatus()).isEqualTo(OrderState.ABNORMAL_REFUNDING);
        assertThat(refunds.findByOrderId(order.getId())).hasSize(1);
    }

    @Test
    void closeAlreadyPaidWithoutAmountQueriesBeforeRefunding() {
        // Given
        OrderEntity order = seedOrder("A1", OrderState.CLOSED);
        gateway.scriptClose(ALREADY_PAID, null);
        gateway.script(order.getOrderNo(), paidObservation(order));
        long outboxId = enqueueClose(order, NOW.minusSeconds(1));

        // When
        OutboxDeliveryOutcome outcome = closeProcessor.process(outbox.getEntity(outboxId));

        // Then
        assertThat(outcome).isEqualTo(OutboxDeliveryOutcome.DELIVERED);
        assertThat(gateway.queryCalls()).isGreaterThanOrEqualTo(1);
        assertThat(reload(order).getStatus()).isEqualTo(OrderState.ABNORMAL_REFUNDING);
    }

    @Test
    void closeNeedsQueryWithClosedObservationMarksGatewayClosed() {
        // Given
        OrderEntity order = seedOrder("A1", OrderState.EXPIRED);
        gateway.scriptClose(NEEDS_QUERY);
        gateway.script(ObservationStatus.CLOSED, order.getOrderNo());
        long outboxId = enqueueClose(order, NOW.minusSeconds(1));

        // When
        OutboxDeliveryOutcome outcome = closeProcessor.process(outbox.getEntity(outboxId));

        // Then
        assertThat(outcome).isEqualTo(OutboxDeliveryOutcome.DELIVERED);
        assertThat(gateway.closeCalls()).isEqualTo(1);
        assertThat(gateway.queryCalls()).isGreaterThanOrEqualTo(1);
        assertThat(reload(order).isGatewayClosed()).isTrue();
    }

    @Test
    void closeNeedsQueryWithPaidObservationStartsAbnormalRefund() {
        // Given
        OrderEntity order = seedOrder("A1", OrderState.EXPIRED);
        gateway.scriptClose(NEEDS_QUERY);
        gateway.script(order.getOrderNo(), paidObservation(order));
        long outboxId = enqueueClose(order, NOW.minusSeconds(1));

        // When
        OutboxDeliveryOutcome outcome = closeProcessor.process(outbox.getEntity(outboxId));

        // Then
        assertThat(outcome).isEqualTo(OutboxDeliveryOutcome.DELIVERED);
        assertThat(reload(order).getStatus()).isEqualTo(OrderState.ABNORMAL_REFUNDING);
    }

    @Test
    void closeNeedsQueryWithUnpaidObservationRetriesBecauseCloseIsUnconfirmed() {
        // Given
        OrderEntity order = seedOrder("A1", OrderState.EXPIRED);
        gateway.scriptClose(NEEDS_QUERY);
        gateway.script(ObservationStatus.UNPAID, order.getOrderNo());
        long outboxId = enqueueClose(order, NOW.minusSeconds(1));

        // When
        OutboxDeliveryOutcome outcome = closeProcessor.process(outbox.getEntity(outboxId));

        // Then
        assertThat(outcome).isEqualTo(OutboxDeliveryOutcome.RETRYABLE);
        assertThat(reload(order).isGatewayClosed()).isFalse();
    }

    @Test
    void retryableCloseFailureBacksOff() {
        // Given
        OrderEntity order = seedOrder("A1", OrderState.EXPIRED);
        gateway.scriptClose(RETRYABLE_FAILURE);
        long outboxId = enqueueClose(order, NOW.minusSeconds(1));

        // When
        sweeper.sweep();

        // Then
        var row = outbox.get(outboxId);
        assertThat(row.status()).isEqualTo(PENDING);
        assertThat(row.retryCount()).isEqualTo(1);
        assertThat(row.nextRetryAt()).isAfter(NOW);
    }

    @Test
    void nonRetryableCloseFailureDeadLettersSetsReconcileAndAlerts() {
        // Given
        OrderEntity order = seedOrder("A1", OrderState.EXPIRED);
        gateway.scriptClose(NON_RETRYABLE_FAILURE);
        long outboxId = enqueueClose(order, NOW.minusSeconds(1));

        // When
        sweeper.sweep();

        // Then
        assertThat(outbox.get(outboxId).status()).isEqualTo(DEAD_LETTER);
        assertThat(reload(order).isNeedReconcile()).isTrue();
        assertThat(alerts.contains("CLOSE_ORDER_EXHAUSTED")).isTrue();
    }

    @Test
    void inventoryCommandSweepAcknowledgesOnlyDuePendingCommands() {
        // Given
        OrderEntity order = seedOrder("A1", OrderState.CLOSED);
        InventoryCommandEntity due = seedInventoryCommand(order, "due", NOW.minusSeconds(1));
        InventoryCommandEntity future = seedInventoryCommand(order, "future", NOW.plusSeconds(60));

        // When
        inventoryProcessor.sweep();

        // Then
        assertThat(inventoryCommands.findById(due.getId()).orElseThrow().getStatus())
                .isEqualTo(SENT);
        assertThat(inventoryCommands.findById(future.getId()).orElseThrow().getStatus())
                .isEqualTo(PENDING);
    }

    private OrderEntity seedOrder(String orderNo, OrderState state) {
        OrderEntity order = OrderFixtures.newPayingOrder(orderNo);
        order.setStatus(state);
        order.setPaymentTimeoutAt(NOW.minusSeconds(60));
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

    private RefundOrderEntity seedRefund(OrderEntity order, String refundId) {
        RefundOrderEntity refund = new RefundOrderEntity();
        refund.setRefundId(refundId);
        refund.setOrder(order);
        refund.setAmountMinor(order.getOrderAmountMinor());
        refund.setRefundedQty(0);
        refund.setStatus(RefundStatus.IN_FLIGHT);
        return refunds.saveAndFlush(refund);
    }

    private InventoryCommandEntity seedInventoryCommand(
            OrderEntity order, String suffix, Instant nextRetryAt) {
        InventoryCommandEntity command = new InventoryCommandEntity();
        command.setOrder(order);
        command.setItemId(order.getItems().get(0).getId());
        command.setCommandType("RELEASE");
        command.setIdempotencyKey("RELEASE:" + order.getId() + ":" + suffix);
        command.setStatus(PENDING);
        command.setRetryCount(0);
        command.setNextRetryAt(nextRetryAt);
        return inventoryCommands.saveAndFlush(command);
    }

    private long enqueueRefund(
            OrderEntity order, RefundOrderEntity refund, Instant nextRetryAt) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("orderId", order.getId());
        payload.put("orderNo", order.getOrderNo());
        payload.put("refundId", refund.getRefundId());
        payload.put("refundAmountMinor", refund.getAmountMinor());
        return outbox.enqueue("ORDER", order.getId(), "REFUND", payload, nextRetryAt);
    }

    private long enqueueStatusCheck(OrderEntity order, Instant nextRetryAt) {
        return outbox.enqueue(
                "ORDER", order.getId(), "STATUS_CHECK", closePayload(order), nextRetryAt);
    }

    private long enqueueClose(OrderEntity order, Instant nextRetryAt) {
        return outbox.enqueue(
                "ORDER", order.getId(), "CLOSE_ORDER", closePayload(order), nextRetryAt);
    }

    private static Map<String, Object> closePayload(OrderEntity order) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("orderId", order.getId());
        payload.put("orderNo", order.getOrderNo());
        return payload;
    }

    private GatewayPaymentObservation paidObservation(OrderEntity order) {
        return GatewayPaymentObservation.paid(
                order.getOrderNo(),
                order.getChannelTxId(),
                ORDER_AMOUNT_MINOR,
                order.getMerchantId(),
                CURRENCY,
                NOW);
    }

    private void markRetryCount(long outboxId, int retryCount) {
        jdbc.update(
                "UPDATE t_gateway_outbox SET retry_count = ? WHERE id = ?",
                retryCount,
                outboxId);
    }

    private OrderEntity reload(OrderEntity order) {
        return orders.findById(order.getId()).orElseThrow();
    }

    /** Fixed clock and shared alert capture for deterministic retry assertions. */
    @TestConfiguration
    static class OutboxTestConfiguration {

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
