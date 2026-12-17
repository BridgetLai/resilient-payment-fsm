package com.resilientpay.payment.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.resilientpay.payment.AbstractIntegrationTest;
import com.resilientpay.payment.persistence.repository.WebhookCallbackRepository;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/** Verifies the demo cashier session bootstrap and demo-only endpoints. */
@AutoConfigureMockMvc
@ActiveProfiles("demo")
@TestPropertySource(properties = {"security.rate-limit-requests=10000"})
class DemoCashierControllerTest extends AbstractIntegrationTest {

    @Autowired MockMvc mockMvc;

    @Autowired ObjectMapper objectMapper;

    @Autowired WebhookCallbackRepository callbacks;

    @Autowired JdbcTemplate jdbc;

    @Test
    void sessionIssuesPosTokenAndSeedsDemoInventory() throws Exception {
        // Given
        String store = "ST-" + shortId();

        // When
        MvcResult session =
                mockMvc.perform(
                                post("/api/v1/demo/cashier/session")
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(
                                                "{\"storeId\":\"%s\",\"terminalId\":\"T01\"}"
                                                        .formatted(store)))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.token").isNotEmpty())
                        .andExpect(jsonPath("$.expiresAt").isNotEmpty())
                        .andExpect(jsonPath("$.storeId").value(store))
                        .andExpect(jsonPath("$.terminalId").value("T01"))
                        .andReturn();

        // Then: token works and inventory was seeded
        String token =
                objectMapper
                        .readTree(session.getResponse().getContentAsString())
                        .get("token")
                        .asText();
        String orderNo = "POS-" + shortId();
        mockMvc.perform(
                        post("/api/v1/pos/orders")
                                .header("Authorization", "Bearer " + token)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        """
                                        {"orderNo":"%s","storeId":"%s","terminalId":"T01",
                                         "basketId":"basket-%s","currency":"CNY",
                                         "items":[{"sku":"SKU-1","qty":2}]}
                                        """
                                                .formatted(orderNo, store, orderNo)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.amount.amountMinor").value(2000));
    }

    @Test
    void sessionRejectsBlankStoreOrTerminal() throws Exception {
        mockMvc.perform(
                        post("/api/v1/demo/cashier/session")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"storeId\":\"\",\"terminalId\":\"T01\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
    }

    @Test
    void simulatePaySuccessMovesOrderToPaidAndRecordsCallback() throws Exception {
        // Given
        String store = "ST-" + shortId();
        String token = startSession(store);
        String orderNo = "POS-" + shortId();
        createOrder(token, store, orderNo);

        // When
        mockMvc.perform(post("/api/v1/demo/cashier/orders/" + orderNo + "/pay-success"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.resultingStatus").value("PAID"))
                .andExpect(jsonPath("$.outcome").value("PROCESSED"));

        // Then
        mockMvc.perform(
                        get("/api/v1/orders/" + orderNo)
                                .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PAID"))
                .andExpect(jsonPath("$.paidAmount.amountMinor").value(2000));
        assertThat(callbacks.findByCallbackId(callbackIdForOrder(orderNo, "PROCESSED")))
                .isPresent();
    }

    @Test
    void simulatePaySuccessUsesStoredOrderMerchantAndAmount() throws Exception {
        // Given
        String store = "ST-" + shortId();
        String token = startSession(store);
        String orderNo = "POS-" + shortId();
        createOrder(token, store, orderNo);

        // When
        mockMvc.perform(post("/api/v1/demo/cashier/orders/" + orderNo + "/pay-success"))
                .andExpect(status().isOk());

        // Then
        String raw =
                jdbc.queryForObject(
                        """
                        SELECT raw_payload FROM t_webhook_callback
                         WHERE JSON_UNQUOTE(JSON_EXTRACT(raw_payload, '$.orderNo')) = ?
                         ORDER BY id DESC LIMIT 1
                        """,
                        String.class,
                        orderNo);
        assertThat(raw).isNotNull();
        var stored = objectMapper.readTree(raw);
        assertThat(stored.get("merchantId").asText()).isEqualTo("M001");
        assertThat(stored.at("/paidAmount/amountMinor").asLong()).isEqualTo(2000L);
    }

    @Test
    void simulatePayFailedMovesOrderToPayFailed() throws Exception {
        // Given
        String store = "ST-" + shortId();
        String token = startSession(store);
        String orderNo = "POS-" + shortId();
        createOrder(token, store, orderNo);

        // When
        mockMvc.perform(post("/api/v1/demo/cashier/orders/" + orderNo + "/pay-failed"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.resultingStatus").value("PAY_FAILED"))
                .andExpect(jsonPath("$.outcome").value("PROCESSED"));

        // Then
        mockMvc.perform(
                        get("/api/v1/orders/" + orderNo)
                                .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.status").value("PAY_FAILED"));
    }

    @Test
    void simulatePaymentOnUnknownOrderIs404() throws Exception {
        mockMvc.perform(post("/api/v1/demo/cashier/orders/UNKNOWN/pay-success"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
    }

    private String startSession(String store) throws Exception {
        MvcResult session =
                mockMvc.perform(
                                post("/api/v1/demo/cashier/session")
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(
                                                "{\"storeId\":\"%s\",\"terminalId\":\"T01\"}"
                                                        .formatted(store)))
                        .andExpect(status().isOk())
                        .andReturn();
        return objectMapper
                .readTree(session.getResponse().getContentAsString())
                .get("token")
                .asText();
    }

    private void createOrder(String token, String store, String orderNo) throws Exception {
        mockMvc.perform(
                        post("/api/v1/pos/orders")
                                .header("Authorization", "Bearer " + token)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        """
                                        {"orderNo":"%s","storeId":"%s","terminalId":"T01",
                                         "basketId":"basket-%s","currency":"CNY",
                                         "items":[{"sku":"SKU-1","qty":2}]}
                                        """
                                                .formatted(orderNo, store, orderNo)))
                .andExpect(status().isCreated());
    }

    private String callbackIdForOrder(String orderNo, String outcome) {
        return jdbc.queryForObject(
                """
                SELECT callback_id FROM t_webhook_callback
                 WHERE JSON_UNQUOTE(JSON_EXTRACT(raw_payload, '$.orderNo')) = ?
                   AND processing_outcome = ?
                 ORDER BY id DESC LIMIT 1
                """,
                String.class,
                orderNo,
                outcome);
    }

    private static String shortId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
