package com.resilientpay.payment.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.resilientpay.payment.AbstractIntegrationTest;
import com.resilientpay.payment.domain.order.OrderState;
import com.resilientpay.payment.domain.refund.RefundStatus;
import com.resilientpay.payment.persistence.OrderFixtures;
import com.resilientpay.payment.persistence.entity.OrderEntity;
import com.resilientpay.payment.persistence.entity.RefundOrderEntity;
import com.resilientpay.payment.persistence.repository.OrderRepository;
import com.resilientpay.payment.persistence.repository.RefundOrderRepository;
import com.resilientpay.payment.persistence.repository.WebhookCallbackRepository;
import com.resilientpay.payment.security.HmacSha256Verifier;
import com.resilientpay.payment.security.WebhookCanonicalizer;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** Verifies signed payment and refund webhooks, duplicate absorption, and replay rejection. */
@AutoConfigureMockMvc
@TestPropertySource(
        properties = {
            "security.webhook-secret=dev-secret",
            "security.internal-token=test-internal",
            "security.manager-token=test-manager",
            "security.rate-limit-requests=10000"
        })
class WebhookControllerTest extends AbstractIntegrationTest {

    private static final String SECRET = "dev-secret";
    private static final long ORDER_AMOUNT_MINOR = 12800L;

    @Autowired MockMvc mockMvc;

    @Autowired OrderRepository orders;

    @Autowired RefundOrderRepository refunds;

    @Autowired WebhookCallbackRepository callbacks;

    @Autowired WebhookCanonicalizer canonicalizer;

    private final HmacSha256Verifier signer = new HmacSha256Verifier(SECRET);

    @BeforeEach
    void reset() {
        // Every event id and nonce is unique, so shared containers stay independent.
    }

    @Test
    void missingSignatureHeaderIs401() throws Exception {
        mockMvc.perform(
                        payRequest("{\"eventId\":\"evt-nohdr\",\"eventType\":\"PAY_SUCCESS\"}")
                                .header("Content-Type", "application/json"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("SIGNATURE_INVALID"));
    }

    @Test
    void channelPathRoutesToTheDefaultWebhookAdapter() throws Exception {
        // Given
        OrderEntity order = seedOrder(OrderState.PAYING, ORDER_AMOUNT_MINOR);
        String body = payBody("evt-channel", order.getOrderNo(), order.getChannelTxId());

        // When / Then
        mockMvc.perform(signed(payRequest("/api/v1/webhooks/default/pay", body), body, null))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.received").value(true));

        assertThat(reload(order).getStatus()).isEqualTo(OrderState.PAID);
    }

    @Test
    void unknownWebhookChannelIs404() throws Exception {
        mockMvc.perform(
                        post("/api/v1/webhooks/unknown/pay")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{}"))
                .andExpect(status().isNotFound());
    }

    @Test
    void invalidSignatureIs401() throws Exception {
        String body = payBody("evt-1", "A1", "tx-A1");
        mockMvc.perform(signed(payRequest(body), body, "bad-signature"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("SIGNATURE_INVALID"));
    }

    @Test
    void validDuplicatePaymentCallbackReturns200AndChangesStateOnce() throws Exception {
        // Given
        OrderEntity order = seedOrder(OrderState.PAYING, ORDER_AMOUNT_MINOR);
        String body = payBody("evt-dupe", order.getOrderNo(), order.getChannelTxId());

        // When / Then
        mockMvc.perform(signed(payRequest(body), body, null))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.received").value(true));
        mockMvc.perform(signed(payRequest(body), body, null))
                .andExpect(status().isOk());

        assertThat(reload(order).getStatus()).isEqualTo(OrderState.PAID);
        assertThat(callbacks.findByCallbackId("evt-dupe")).isPresent();
    }

    @Test
    void replayedNonceIs401() throws Exception {
        // Given
        OrderEntity order = seedOrder(OrderState.PAYING, ORDER_AMOUNT_MINOR);
        String body = payBody("evt-replay", order.getOrderNo(), order.getChannelTxId());
        long timestamp = Instant.now().getEpochSecond();
        String nonce = "nonce-" + UUID.randomUUID();
        String signature = signature(timestamp, nonce, body);

        mockMvc.perform(
                        payRequest(body)
                                .header("X-Signature", signature)
                                .header("X-Signature-Algorithm", "HMAC_SHA256")
                                .header("X-Timestamp", Long.toString(timestamp))
                                .header("X-Nonce", nonce)
                                .header("X-Key-Id", "key-1"))
                .andExpect(status().isOk());

        // When / Then
        mockMvc.perform(
                        payRequest(body)
                                .header("X-Signature", signature)
                                .header("X-Signature-Algorithm", "HMAC_SHA256")
                                .header("X-Timestamp", Long.toString(timestamp))
                                .header("X-Nonce", nonce)
                                .header("X-Key-Id", "key-1"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("REPLAY_REJECTED"));
    }

    @Test
    void unknownOrderStillReturns200AndKeepsTheCallback() throws Exception {
        // Given
        String body = payBody("evt-unknown", "UNKNOWN-ORDER", "tx-unknown");

        // When / Then
        mockMvc.perform(signed(payRequest(body), body, null))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.received").value(true));

        assertThat(callbacks.findByCallbackId("evt-unknown")).isPresent();
    }

    @Test
    void refundCallbackSettlesTheRefund() throws Exception {
        // Given
        OrderEntity order = seedOrder(OrderState.REFUNDING, ORDER_AMOUNT_MINOR);
        RefundOrderEntity refund = seedRefund(order, "RF-1", 4800L);
        String body = refundBody("evt-refund", order.getOrderNo(), refund.getRefundId());

        // When / Then
        mockMvc.perform(signed(refundRequest(body), body, null))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.received").value(true));

        assertThat(refunds.findByRefundId("RF-1").orElseThrow().getStatus())
                .isEqualTo(RefundStatus.REFUND_SUCCESS);
        assertThat(reload(order).getStatus()).isEqualTo(OrderState.PARTIAL_REFUNDED);
    }

    private MockHttpServletRequestBuilder payRequest(String body) {
        return payRequest("/api/v1/webhooks/pay", body);
    }

    private MockHttpServletRequestBuilder payRequest(String path, String body) {
        return post(path)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body.getBytes(StandardCharsets.UTF_8));
    }

    private MockHttpServletRequestBuilder refundRequest(String body) {
        return post("/api/v1/webhooks/refund")
                .contentType(MediaType.APPLICATION_JSON)
                .content(body.getBytes(StandardCharsets.UTF_8));
    }

    private MockHttpServletRequestBuilder signed(
            MockHttpServletRequestBuilder request, String body, String forcedSignature) {
        long timestamp = Instant.now().getEpochSecond();
        String nonce = "nonce-" + UUID.randomUUID();
        String signature =
                forcedSignature == null ? signature(timestamp, nonce, body) : forcedSignature;
        return request.header("X-Signature", signature)
                .header("X-Signature-Algorithm", "HMAC_SHA256")
                .header("X-Timestamp", Long.toString(timestamp))
                .header("X-Nonce", nonce)
                .header("X-Key-Id", "key-1");
    }

    private String signature(long timestamp, String nonce, String body) {
        return signer.sign(
                canonicalizer.canonicalize(
                        Long.toString(timestamp),
                        nonce,
                        body.getBytes(StandardCharsets.UTF_8)));
    }

    private OrderEntity seedOrder(OrderState state, long paidAmountMinor) {
        OrderEntity order = OrderFixtures.newPayingOrder("A1-" + shortId());
        order.setStatus(state);
        order.setChannelTxId("tx-" + order.getOrderNo());
        order.setPaidAmountMinor(paidAmountMinor);
        order.setPaymentTimeoutAt(Instant.now().minusSeconds(60));
        return orders.saveAndFlush(order);
    }

    private RefundOrderEntity seedRefund(OrderEntity order, String refundId, long amountMinor) {
        RefundOrderEntity refund = new RefundOrderEntity();
        refund.setRefundId(refundId);
        refund.setOrder(order);
        refund.setAmountMinor(amountMinor);
        refund.setRefundedQty(0);
        refund.setStatus(RefundStatus.IN_FLIGHT);
        return refunds.saveAndFlush(refund);
    }

    private OrderEntity reload(OrderEntity order) {
        return orders.findById(order.getId()).orElseThrow();
    }

    private String payBody(String eventId, String orderNo, String channelTxId) {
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
                .formatted(eventId, orderNo, channelTxId, ORDER_AMOUNT_MINOR);
    }

    private String refundBody(String eventId, String orderNo, String refundId) {
        return """
               {
                 "eventId": "%s",
                 "eventType": "REFUND_CALLBACK_SUCCESS",
                 "merchantId": "M001",
                 "orderNo": "%s",
                 "refundId": "%s",
                 "settledAmount": {"currency": "CNY", "amountMinor": 4800},
                 "failureCode": null,
                 "settledAt": "2026-12-03T10:25:00Z"
               }
               """
                .formatted(eventId, orderNo, refundId);
    }

    private static String shortId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
