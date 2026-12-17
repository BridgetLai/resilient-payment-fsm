package com.resilientpay.payment.web;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.resilientpay.payment.AbstractIntegrationTest;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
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

    private static String shortId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
