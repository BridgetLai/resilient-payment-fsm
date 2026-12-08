package com.resilientpay.payment.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import com.resilientpay.payment.AbstractIntegrationTest;
import com.resilientpay.payment.inventory.FakeInventoryClient;
import com.resilientpay.payment.inventory.InventoryResult;
import com.resilientpay.payment.persistence.OrderFixtures;
import com.resilientpay.payment.persistence.entity.InventoryCommandEntity;
import com.resilientpay.payment.persistence.entity.OrderEntity;
import com.resilientpay.payment.persistence.repository.InventoryCommandRepository;
import com.resilientpay.payment.persistence.repository.OrderRepository;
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
 * Verifies that pending inventory commands are delivered to the external inventory port with
 * idempotency, backoff, dead-lettering, and per-order ordering.
 */
class InventoryCommandProcessorTest extends AbstractIntegrationTest {

    private static final Instant NOW = Instant.parse("2026-12-06T02:00:00Z");

    @Autowired InventoryCommandProcessor processor;

    @Autowired FakeInventoryClient client;

    @Autowired InventoryCommandRepository commands;

    @Autowired OrderRepository orders;

    @Autowired OutboxTestAlertSink alerts;

    @Autowired JdbcTemplate jdbc;

    @BeforeEach
    void reset() {
        jdbc.update("DELETE FROM t_inventory_command");
        jdbc.update("DELETE FROM t_inventory_reservation");
        jdbc.update("DELETE FROM t_order_item");
        jdbc.update("DELETE FROM t_order");
        client.reset();
        alerts.clear();
    }

    @Test
    void acceptedCommandIsSentAndCallsTheExternalPort() {
        // Given
        OrderEntity order = seedOrder("A1");
        InventoryCommandEntity command = seedCommand(order, "RESERVE", NOW.minusSeconds(1));

        // When
        processor.sweep();

        // Then
        assertThat(status(command)).isEqualTo("SENT");
        assertThat(client.reserveCalls()).isEqualTo(1);
        assertThat(client.requests()).hasSize(1);
        assertThat(client.requests().get(0).idempotencyKey())
                .isEqualTo(command.getIdempotencyKey());
        assertThat(client.requests().get(0).orderNo()).isEqualTo(order.getOrderNo());
        assertThat(client.requests().get(0).storeId()).isEqualTo(order.getStoreId());
        assertThat(client.requests().get(0).sku()).isEqualTo(order.getItems().get(0).getSku());
        assertThat(client.requests().get(0).quantity()).isEqualTo(order.getItems().get(0).getQty());
    }

    @Test
    void retryableFailureIncrementsRetryAndBacksOff() {
        // Given
        OrderEntity order = seedOrder("A1");
        InventoryCommandEntity command = seedCommand(order, "RESERVE", NOW.minusSeconds(1));
        client.script(command.getIdempotencyKey(), InventoryResult.retryable("INVENTORY_DOWN"));

        // When
        processor.sweep();

        // Then
        InventoryCommandEntity reloaded = reload(command);
        assertThat(reloaded.getStatus()).isEqualTo("PENDING");
        assertThat(reloaded.getRetryCount()).isEqualTo(1);
        assertThat(reloaded.getNextRetryAt()).isAfter(NOW);
        assertThat(reloaded.getLastError()).contains("INVENTORY_DOWN");
    }

    @Test
    void nonRetryableRejectionDeadLettersAndAlerts() {
        // Given
        OrderEntity order = seedOrder("A1");
        InventoryCommandEntity command = seedCommand(order, "CONSUME", NOW.minusSeconds(1));
        client.script(command.getIdempotencyKey(), InventoryResult.rejected("SKU_RETIRED"));

        // When
        processor.sweep();

        // Then
        assertThat(status(command)).isEqualTo("DEAD_LETTER");
        assertThat(alerts.contains(InventoryCommandProcessor.INVENTORY_COMMAND_DEAD_LETTER))
                .isTrue();
    }

    @Test
    void exhaustedCommandDeadLettersWithoutCallingThePort() {
        // Given
        OrderEntity order = seedOrder("A1");
        InventoryCommandEntity command = seedCommand(order, "RELEASE", NOW.minusSeconds(1));
        markRetryCount(command, 6);

        // When
        processor.sweep();

        // Then
        assertThat(status(command)).isEqualTo("DEAD_LETTER");
        assertThat(client.releaseCalls()).isZero();
    }

    @Test
    void retryableReserveBlocksLaterCommandsForTheSameOrder() {
        // Given
        OrderEntity order = seedOrder("A1");
        InventoryCommandEntity reserve = seedCommand(order, "RESERVE", NOW.minusSeconds(1));
        InventoryCommandEntity consume = seedCommand(order, "CONSUME", NOW.minusSeconds(1));
        client.script(reserve.getIdempotencyKey(), InventoryResult.retryable("INVENTORY_DOWN"));

        // When
        processor.sweep();

        // Then
        assertThat(status(reserve)).isEqualTo("PENDING");
        assertThat(status(consume)).isEqualTo("PENDING");
        assertThat(client.reserveCalls()).isEqualTo(1);
        assertThat(client.consumeCalls()).isZero();
    }

    @Test
    void deadLetteredPredecessorDeadLettersLaterCommand() {
        // Given
        OrderEntity order = seedOrder("A1");
        InventoryCommandEntity reserve = seedCommand(order, "RESERVE", NOW.minusSeconds(1));
        InventoryCommandEntity consume = seedCommand(order, "CONSUME", NOW.minusSeconds(1));
        jdbc.update("UPDATE t_inventory_command SET status = 'DEAD_LETTER' WHERE id = ?", reserve.getId());

        // When
        processor.sweep();

        // Then
        assertThat(status(consume)).isEqualTo("DEAD_LETTER");
        assertThat(client.consumeCalls()).isZero();
    }

    @Test
    void futurePendingCommandBlocksLaterDueCommandForTheSameOrder() {
        // Given
        OrderEntity order = seedOrder("A1");
        InventoryCommandEntity reserve = seedCommand(order, "RESERVE", NOW.plusSeconds(60));
        InventoryCommandEntity consume = seedCommand(order, "CONSUME", NOW.minusSeconds(1));

        // When
        processor.sweep();

        // Then
        assertThat(status(reserve)).isEqualTo("PENDING");
        assertThat(status(consume)).isEqualTo("PENDING");
        assertThat(client.consumeCalls()).isZero();
    }

    private OrderEntity seedOrder(String orderNo) {
        OrderEntity order = OrderFixtures.newPayingOrder(orderNo);
        order.setPaymentTimeoutAt(NOW.minusSeconds(60));
        return orders.saveAndFlush(order);
    }

    private InventoryCommandEntity seedCommand(
            OrderEntity order, String type, Instant nextRetryAt) {
        InventoryCommandEntity command = new InventoryCommandEntity();
        command.setOrder(order);
        command.setItemId(order.getItems().get(0).getId());
        command.setCommandType(type);
        command.setIdempotencyKey(type + ":" + order.getId() + ":" + command.getItemId());
        command.setStatus("PENDING");
        command.setRetryCount(0);
        command.setNextRetryAt(nextRetryAt);
        return commands.saveAndFlush(command);
    }

    private void markRetryCount(InventoryCommandEntity command, int retryCount) {
        jdbc.update(
                "UPDATE t_inventory_command SET retry_count = ? WHERE id = ?",
                retryCount,
                command.getId());
    }

    private String status(InventoryCommandEntity command) {
        return reload(command).getStatus();
    }

    private InventoryCommandEntity reload(InventoryCommandEntity command) {
        return commands.findById(command.getId()).orElseThrow();
    }

    /** Fixed clock so retry times are deterministic. */
    @TestConfiguration
    static class FixedClockConfiguration {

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
