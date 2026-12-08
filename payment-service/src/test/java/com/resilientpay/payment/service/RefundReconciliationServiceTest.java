package com.resilientpay.payment.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.resilientpay.payment.AbstractIntegrationTest;
import com.resilientpay.payment.domain.order.OrderState;
import com.resilientpay.payment.domain.refund.RefundStatus;
import com.resilientpay.payment.gateway.FakePaymentGateway;
import com.resilientpay.payment.gateway.GatewayPaymentObservation;
import com.resilientpay.payment.gateway.GatewayRefundObservation;
import com.resilientpay.payment.persistence.OrderFixtures;
import com.resilientpay.payment.persistence.entity.OrderEntity;
import com.resilientpay.payment.persistence.entity.WebhookCallbackEntity;
import com.resilientpay.payment.persistence.repository.OrderRepository;
import com.resilientpay.payment.persistence.repository.RefundOrderRepository;
import com.resilientpay.payment.persistence.repository.WebhookCallbackRepository;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Verifies automatic reconciliation of orphan refund callbacks: payment confirmation, gateway
 * refund confirmation, refund-record creation, and the manual reconciliation hand-off.
 */
class RefundReconciliationServiceTest extends AbstractIntegrationTest {

    private static final long ORDER_AMOUNT_MINOR = 12800L;
    private static final long REFUND_AMOUNT_MINOR = 4800L;

    @Autowired RefundReconciliationService reconciliation;

    @Autowired OrderRepository orders;

    @Autowired RefundOrderRepository refunds;

    @Autowired WebhookCallbackRepository callbacks;

    @Autowired FakePaymentGateway gateway;

    @Autowired JdbcTemplate jdbc;

    @BeforeEach
    void reset() {
        jdbc.update("DELETE FROM t_webhook_callback");
        jdbc.update("DELETE FROM t_gateway_outbox");
        jdbc.update("DELETE FROM t_inventory_command");
        jdbc.update("DELETE FROM t_refund_order");
        jdbc.update("DELETE FROM t_inventory_reservation");
        jdbc.update("DELETE FROM t_order_item");
        jdbc.update("DELETE FROM t_order");
        gateway.reset();
    }

    @Test
    void payingOrderWithOrphanRefundIsReconciledToManual() throws Exception {
        // Given
        OrderEntity order = seedOrder(OrderState.PAYING);
        String refundId = "RF-" + shortId();
        seedCallback(order, refundId);
        gateway.script(
                order.getOrderNo(),
                GatewayPaymentObservation.paid(
                        order.getOrderNo(),
                        order.getChannelTxId(),
                        ORDER_AMOUNT_MINOR,
                        order.getMerchantId(),
                        order.getCurrency(),
                        Instant.now()));
        gateway.scriptRefundObservation(
                refundId,
                GatewayRefundObservation.matched(
                        refundId, "gw-" + refundId, REFUND_AMOUNT_MINOR, order.getCurrency()));

        // When
        reconciliation.sweep();

        // Then
        OrderEntity reloaded = orders.findById(order.getId()).orElseThrow();
        assertThat(reloaded.getStatus()).isEqualTo(OrderState.REFUND_MANUAL_REQUIRED);
        assertThat(reloaded.isNeedReconcile()).isTrue();

        var refund = refunds.findByRefundId(refundId).orElseThrow();
        assertThat(refund.getStatus()).isEqualTo(RefundStatus.REFUND_SUCCESS);
        assertThat(refund.getAmountMinor()).isEqualTo(REFUND_AMOUNT_MINOR);
        assertThat(refund.getSettledAmountMinor()).isEqualTo(REFUND_AMOUNT_MINOR);

        assertThat(callbackOutcome(order)).isEqualTo("RECONCILED");
    }

    @Test
    void paidOrderWithOrphanRefundIsReconciledToManual() throws Exception {
        // Given
        OrderEntity order = seedOrder(OrderState.PAID);
        String refundId = "RF-" + shortId();
        seedCallback(order, refundId);
        gateway.scriptRefundObservation(
                refundId,
                GatewayRefundObservation.matched(
                        refundId, "gw-" + refundId, REFUND_AMOUNT_MINOR, order.getCurrency()));

        // When
        reconciliation.sweep();

        // Then
        assertThat(orders.findById(order.getId()).orElseThrow().getStatus())
                .isEqualTo(OrderState.REFUND_MANUAL_REQUIRED);
        assertThat(refunds.findByRefundId(refundId)).isPresent();
        assertThat(callbackOutcome(order)).isEqualTo("RECONCILED");
    }

    @Test
    void unpaidPaymentLeavesTheCallbackForManualReconciliation() throws Exception {
        // Given
        OrderEntity order = seedOrder(OrderState.PAYING);
        String refundId = "RF-" + shortId();
        seedCallback(order, refundId);
        gateway.script(order.getOrderNo(), GatewayPaymentObservation.unpaid(order.getOrderNo()));

        // When
        reconciliation.sweep();

        // Then
        assertThat(orders.findById(order.getId()).orElseThrow().getStatus())
                .isEqualTo(OrderState.PAYING);
        assertThat(refunds.findByRefundId(refundId)).isEmpty();
        assertThat(callbackOutcome(order)).isEqualTo("ANOMALY");
    }

    @Test
    void mismatchedGatewayRefundLeavesTheCallbackForManualReconciliation() throws Exception {
        // Given
        OrderEntity order = seedOrder(OrderState.PAID);
        String refundId = "RF-" + shortId();
        seedCallback(order, refundId);
        gateway.scriptRefundObservation(
                refundId,
                GatewayRefundObservation.mismatched(
                        refundId, "gw-" + refundId, REFUND_AMOUNT_MINOR - 1, order.getCurrency()));

        // When
        reconciliation.sweep();

        // Then
        assertThat(orders.findById(order.getId()).orElseThrow().getStatus())
                .isEqualTo(OrderState.PAID);
        assertThat(refunds.findByRefundId(refundId)).isEmpty();
        assertThat(callbackOutcome(order)).isEqualTo("ANOMALY");
    }

    private OrderEntity seedOrder(OrderState state) {
        String orderNo = "RC-" + shortId();
        OrderEntity order = OrderFixtures.newPayingOrder(orderNo);
        order.setStatus(state);
        order.setChannelTxId("tx-" + orderNo);
        order.setPaidAmountMinor(ORDER_AMOUNT_MINOR);
        order.setPaymentTimeoutAt(Instant.now().plusSeconds(300));
        return orders.saveAndFlush(order);
    }

    private void seedCallback(OrderEntity order, String refundId) {
        String eventId = "evt-" + shortId();
        String rawPayload =
                """
                {"eventId":"%s","eventType":"REFUND_CALLBACK_SUCCESS","merchantId":"%s",
                 "orderNo":"%s","refundId":"%s",
                 "settledAmount":{"currency":"%s","amountMinor":%d},
                 "failureCode":null,"settledAt":"2026-12-07T00:00:00Z"}
                """
                        .formatted(
                                eventId,
                                order.getMerchantId(),
                                order.getOrderNo(),
                                refundId,
                                order.getCurrency(),
                                REFUND_AMOUNT_MINOR);
        WebhookCallbackEntity row = new WebhookCallbackEntity();
        row.setCallbackId(eventId);
        row.setSource("GATEWAY");
        row.setEventType("REFUND_CALLBACK_SUCCESS");
        row.setVerificationResult("VERIFIED");
        row.setProcessingOutcome("ANOMALY");
        row.setReplayMarker(false);
        row.setRawPayload(rawPayload);
        callbacks.saveAndFlush(row);
    }

    private String callbackOutcome(OrderEntity order) {
        return callbacks.findAll().stream()
                .filter(row -> row.getRawPayload().contains(order.getOrderNo()))
                .findFirst()
                .orElseThrow()
                .getProcessingOutcome();
    }

    private static String shortId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
