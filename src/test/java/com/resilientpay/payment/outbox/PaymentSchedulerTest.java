package com.resilientpay.payment.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import com.resilientpay.payment.AbstractIntegrationTest;
import com.resilientpay.payment.domain.order.OrderState;
import com.resilientpay.payment.persistence.OrderFixtures;
import com.resilientpay.payment.persistence.entity.OrderEntity;
import com.resilientpay.payment.persistence.repository.OrderRepository;
import com.resilientpay.payment.service.OutboxService;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

/** Verifies that the production scheduler delegates to the gateway-side workers. */
class PaymentSchedulerTest extends AbstractIntegrationTest {

    @Autowired PaymentScheduler scheduler;

    @Autowired OrderRepository orders;

    @Autowired OutboxService outbox;

    @Autowired JdbcTemplate jdbc;

    @Autowired Clock clock;

    @Test
    void sweepOutboxProcessesDueGatewayRows() {
        // Given
        OrderEntity order = OrderFixtures.newPayingOrder("A1-" + Instant.now().toEpochMilli());
        order.setPaymentTimeoutAt(Instant.now().minusSeconds(60));
        order.setChannelTxId("tx-" + order.getOrderNo());
        order = orders.saveAndFlush(order);
        long outboxId = insertStatusCheck(order);

        // When
        scheduler.runOutboxSweep();

        // Then
        assertThat(
                        jdbc.queryForObject(
                                "SELECT status FROM t_gateway_outbox WHERE id = ?",
                                String.class,
                                outboxId))
                .isEqualTo("SENT");
        assertThat(orders.findById(order.getId()).orElseThrow().getStatus())
                .isEqualTo(OrderState.EXPIRED);
    }

    private long insertStatusCheck(OrderEntity order) {
        return outbox.enqueue(
                "ORDER",
                order.getId(),
                "STATUS_CHECK",
                Map.of("orderId", order.getId(), "orderNo", order.getOrderNo()),
                clock.instant().minusSeconds(1));
    }
}
