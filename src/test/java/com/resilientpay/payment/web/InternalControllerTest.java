package com.resilientpay.payment.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.resilientpay.payment.AbstractIntegrationTest;
import com.resilientpay.payment.domain.order.OrderState;
import com.resilientpay.payment.gateway.FakePaymentGateway;
import com.resilientpay.payment.gateway.GatewayPaymentObservation;
import com.resilientpay.payment.persistence.OrderFixtures;
import com.resilientpay.payment.persistence.entity.OrderEntity;
import com.resilientpay.payment.persistence.entity.WebhookCallbackEntity;
import com.resilientpay.payment.persistence.repository.OrderRepository;
import com.resilientpay.payment.persistence.repository.WebhookCallbackRepository;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/** Verifies internal status checks, callback replay, shortfall queries, and demo-profile gating. */
@AutoConfigureMockMvc
@TestPropertySource(
        properties = {
            "security.internal-token=test-internal",
            "security.webhook-secret=dev-secret",
            "security.rate-limit-requests=10000"
        })
class InternalControllerTest extends AbstractIntegrationTest {

    private static final String INTERNAL = "test-internal";
    private static final long ORDER_AMOUNT_MINOR = 12800L;

    @Autowired MockMvc mockMvc;

    @Autowired OrderRepository orders;

    @Autowired WebhookCallbackRepository callbacks;

    @Autowired FakePaymentGateway gateway;

    @Autowired JdbcTemplate jdbc;

    @Test
    void demoEndpointsAre404WithoutDemoProfile() throws Exception {
        mockMvc.perform(
                        post("/api/v1/internal/demo/gateway/UP")
                                .header("X-Internal-Token", INTERNAL))
                .andExpect(status().isNotFound());
    }

    @Test
    void internalEndpointsRequireToken() throws Exception {
        mockMvc.perform(post("/api/v1/internal/orders/A1/status-check"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }

    @Test
    void statusCheckReturnsObservationAndResultingStatus() throws Exception {
        // Given
        OrderEntity order = seedOrder(OrderState.PAYING);
        gateway.script(
                order.getOrderNo(),
                GatewayPaymentObservation.paid(
                        order.getOrderNo(),
                        order.getChannelTxId(),
                        ORDER_AMOUNT_MINOR,
                        "M001",
                        "CNY",
                        Instant.now()));

        // When / Then
        mockMvc.perform(
                        post("/api/v1/internal/orders/" + order.getOrderNo() + "/status-check")
                                .header("X-Internal-Token", INTERNAL))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.observation").value("PAID"))
                .andExpect(jsonPath("$.resultingStatus").value("PAID"))
                .andExpect(jsonPath("$.needReconcile").value(false));
    }

    @Test
    void storedCallbackCanBeReplayedIdempotently() throws Exception {
        // Given
        OrderEntity order = seedOrder(OrderState.PAYING);
        String callbackId = "evt-replay-" + shortId();
        WebhookCallbackEntity row = new WebhookCallbackEntity();
        row.setCallbackId(callbackId);
        row.setSource("GATEWAY");
        row.setEventType("PAY_SUCCESS");
        row.setVerificationResult("VERIFIED");
        row.setProcessingOutcome("DEFERRED");
        row.setReplayMarker(false);
        row.setRawPayload(payPayload(callbackId, order));
        callbacks.saveAndFlush(row);

        // When / Then
        mockMvc.perform(
                        post("/api/v1/internal/webhooks/" + callbackId + "/replay")
                                .header("X-Internal-Token", INTERNAL))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.resultingStatus").value("PAID"));

        assertThat(callbacks.findByCallbackId(callbackId).orElseThrow().isReplayMarker()).isTrue();
    }

    @Test
    void inventoryShortfallsAreQueryable() throws Exception {
        // Given
        String storeId = "ST-" + shortId();
        jdbc.update(
                """
                INSERT INTO t_audit_log
                    (aggregate_type, aggregate_id, `event`, outcome, detail, version)
                VALUES ('STORE', ?, 'ONLINE_ALLOCATION_SHORTFALL', 'OPEN', ?, 0)
                """,
                storeId,
                """
                {"orderNo":"A1","sku":"SKU-1","qty":1,"status":"OPEN"}
                """);

        // When / Then
        mockMvc.perform(
                        get("/api/v1/internal/inventory/shortfalls")
                                .param("storeId", storeId)
                                .header("X-Internal-Token", INTERNAL))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].sku").value("SKU-1"))
                .andExpect(jsonPath("$.items[0].qty").value(1))
                .andExpect(jsonPath("$.total").value(1));
    }

    private OrderEntity seedOrder(OrderState state) {
        OrderEntity order = OrderFixtures.newPayingOrder("A1-" + shortId());
        order.setStatus(state);
        order.setChannelTxId("tx-" + order.getOrderNo());
        order.setPaymentTimeoutAt(Instant.now().minusSeconds(60));
        return orders.saveAndFlush(order);
    }

    private String payPayload(String eventId, OrderEntity order) {
        return """
               {
                 "eventId": "%s",
                 "eventType": "PAY_SUCCESS",
                 "merchantId": "M001",
                 "orderNo": "%s",
                 "channelTxId": "%s",
                 "paidAmount": {"currency": "CNY", "amountMinor": %d},
                 "paidAt": "2026-12-03T10:05:00Z",
                 "failureCode": null
               }
               """
                .formatted(eventId, order.getOrderNo(), order.getChannelTxId(), ORDER_AMOUNT_MINOR);
    }

    private static String shortId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
