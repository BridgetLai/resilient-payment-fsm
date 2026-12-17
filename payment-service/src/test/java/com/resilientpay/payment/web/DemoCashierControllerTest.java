package com.resilientpay.payment.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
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
    void sessionSeedsAllDemoSkuInventoryRows() throws Exception {
        // Given / When
        String store = "ST-" + shortId();
        startSession(store);

        // Then
        Integer seeded =
                jdbc.queryForObject(
                        """
                        SELECT COUNT(*)
                          FROM t_store_inventory
                         WHERE store_id = ?
                           AND sku IN ('SKU-1', 'SKU-2', 'SKU-3')
                           AND allocated_qty = 1000
                           AND pos_hold_qty = 0
                           AND online_hold_qty = 0
                           AND safety_stock = 0
                        """,
                        Integer.class,
                        store);
        assertThat(seeded).isEqualTo(3);
    }

    @Test
    void multiLineOrderReservesEachDemoSkuAndReturnsAllItems() throws Exception {
        // Given
        String store = "ST-" + shortId();
        String token = startSession(store);
        String orderNo = "POS-" + shortId();

        // When
        mockMvc.perform(
                        post("/api/v1/pos/orders")
                                .header("Authorization", "Bearer " + token)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        """
                                        {"orderNo":"%s","storeId":"%s","terminalId":"T01",
                                         "basketId":"basket-%s","currency":"CNY",
                                         "items":[{"sku":"SKU-1","qty":2},{"sku":"SKU-2","qty":1}]}
                                        """
                                                .formatted(orderNo, store, orderNo)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.amount.amountMinor").value(3000));

        // Then
        mockMvc.perform(
                        get("/api/v1/orders/" + orderNo)
                                .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(2));
        assertThat(
                        jdbc.queryForObject(
                                "SELECT pos_hold_qty FROM t_store_inventory WHERE store_id = ? AND sku = 'SKU-1'",
                                Integer.class,
                                store))
                .isEqualTo(2);
        assertThat(
                        jdbc.queryForObject(
                                "SELECT pos_hold_qty FROM t_store_inventory WHERE store_id = ? AND sku = 'SKU-2'",
                                Integer.class,
                                store))
                .isEqualTo(1);
    }

    @Test
    void sessionDoesNotOverwriteExistingStoreInventoryHolds() throws Exception {
        // Given: terminal T01 has an open order holding two units of SKU-1
        String store = "ST-" + shortId();
        String token = startSession(store);
        String orderNo = "POS-" + shortId();
        createOrder(token, store, orderNo);

        // When: another terminal enters a cashier session for the same store
        mockMvc.perform(
                        post("/api/v1/demo/cashier/session")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        "{\"storeId\":\"%s\",\"terminalId\":\"T02\"}"
                                                .formatted(store)))
                .andExpect(status().isOk());

        // Then: the existing hold is preserved and the open order can still settle
        java.util.Map<String, Object> pool =
                jdbc.queryForMap(
                        """
                        SELECT allocated_qty, pos_hold_qty
                          FROM t_store_inventory
                         WHERE store_id = ? AND sku = 'SKU-1'
                        """,
                        store);
        assertThat(((Number) pool.get("allocated_qty")).intValue()).isEqualTo(1000);
        assertThat(((Number) pool.get("pos_hold_qty")).intValue()).isEqualTo(2);
        mockMvc.perform(post("/api/v1/demo/cashier/orders/" + orderNo + "/pay-success"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.resultingStatus").value("PAID"));
    }

    @Test
    void nonCashierDemoPathStillRequiresBearerInDemoProfile() throws Exception {
        mockMvc.perform(get("/api/v1/demo/not-cashier"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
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
        assertThat(callbacks.findByCallbackId(callbackIdForOrder(orderNo, "PROCESSED")))
                .isPresent();
    }

    @Test
    void simulateDuplicateAndContradictoryPaymentCallbacksMapOutcomes() throws Exception {
        // Given
        String store = "ST-" + shortId();
        String token = startSession(store);
        String orderNo = "POS-" + shortId();
        createOrder(token, store, orderNo);
        mockMvc.perform(post("/api/v1/demo/cashier/orders/" + orderNo + "/pay-success"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.outcome").value("PROCESSED"));

        // When: same payment success arrives again
        mockMvc.perform(post("/api/v1/demo/cashier/orders/" + orderNo + "/pay-success"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.resultingStatus").value("PAID"))
                .andExpect(jsonPath("$.duplicate").value(true))
                .andExpect(jsonPath("$.outcome").value("DUPLICATE"));

        // Then: a contradictory failure after payment is an anomaly, not a state change
        mockMvc.perform(post("/api/v1/demo/cashier/orders/" + orderNo + "/pay-failed"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.resultingStatus").value("PAID"))
                .andExpect(jsonPath("$.outcome").value("ANOMALY"));
        assertThat(callbacks.findByCallbackId(callbackIdForOrder(orderNo, "DUPLICATE")))
                .isPresent();
        assertThat(callbacks.findByCallbackId(callbackIdForOrder(orderNo, "ANOMALY")))
                .isPresent();
    }

    @Test
    void simulatePaymentOnUnknownOrderIs404() throws Exception {
        mockMvc.perform(post("/api/v1/demo/cashier/orders/UNKNOWN/pay-success"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
    }

    @Test
    void simulateRefundSuccessSettlesRefundAndWritesRefundOutbox() throws Exception {
        // Given
        PaidOrder paid = paidOrder("ST-" + shortId());
        String refundId = initiateRefund(paid.token(), paid.orderNo(), paid.itemId(), 1);

        // When
        mockMvc.perform(
                        post("/api/v1/demo/cashier/orders/"
                                        + paid.orderNo()
                                        + "/refund-success")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"refundId\":\"%s\"}".formatted(refundId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.resultingStatus").value("PARTIAL_REFUNDED"))
                .andExpect(jsonPath("$.outcome").value("PROCESSED"));

        // Then
        mockMvc.perform(
                        get("/api/v1/orders/" + paid.orderNo())
                                .header("Authorization", "Bearer " + paid.token()))
                .andExpect(jsonPath("$.status").value("PARTIAL_REFUNDED"))
                .andExpect(jsonPath("$.refunds[0].status").value("REFUND_SUCCESS"));
        assertThat(outboxRows(paid.orderNo()))
                .anySatisfy(row -> assertThat(row).contains("REFUND", refundId));
        String raw =
                jdbc.queryForObject(
                        """
                        SELECT raw_payload FROM t_webhook_callback
                         WHERE JSON_UNQUOTE(JSON_EXTRACT(raw_payload, '$.orderNo')) = ?
                           AND event_type = 'REFUND_CALLBACK_SUCCESS'
                         ORDER BY id DESC LIMIT 1
                        """,
                        String.class,
                        paid.orderNo());
        assertThat(raw).isNotNull();
        var stored = objectMapper.readTree(raw);
        assertThat(stored.get("merchantId").asText()).isEqualTo("M001");
        assertThat(stored.at("/settledAmount/amountMinor").asLong()).isEqualTo(1000L);
        assertThat(callbacks.findByCallbackId(callbackIdForOrder(paid.orderNo(), "PROCESSED")))
                .isPresent();
    }

    @Test
    void simulateRefundNonRetryableFailureRequiresManualResolution() throws Exception {
        PaidOrder paid = paidOrder("ST-" + shortId());
        String refundId = initiateRefund(paid.token(), paid.orderNo(), paid.itemId(), 1);

        mockMvc.perform(
                        post("/api/v1/demo/cashier/orders/"
                                        + paid.orderNo()
                                        + "/refund-failed")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        "{\"refundId\":\"%s\",\"failureKind\":\"NON_RETRYABLE\"}"
                                                .formatted(refundId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.resultingStatus").value("REFUND_MANUAL_REQUIRED"))
                .andExpect(jsonPath("$.outcome").value("PROCESSED"));

        mockMvc.perform(
                        get("/api/v1/orders/" + paid.orderNo())
                                .header("Authorization", "Bearer " + paid.token()))
                .andExpect(jsonPath("$.status").value("REFUND_MANUAL_REQUIRED"))
                .andExpect(jsonPath("$.refunds[0].status").value("REFUND_REJECTED"));
    }

    @Test
    void simulateRefundRetryableFailureKeepsOrderRefunding() throws Exception {
        PaidOrder paid = paidOrder("ST-" + shortId());
        String refundId = initiateRefund(paid.token(), paid.orderNo(), paid.itemId(), 1);

        mockMvc.perform(
                        post("/api/v1/demo/cashier/orders/"
                                        + paid.orderNo()
                                        + "/refund-failed")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        "{\"refundId\":\"%s\",\"failureKind\":\"RETRYABLE\"}"
                                                .formatted(refundId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.resultingStatus").value("REFUNDING"));

        mockMvc.perform(
                        get("/api/v1/orders/" + paid.orderNo())
                                .header("Authorization", "Bearer " + paid.token()))
                .andExpect(jsonPath("$.status").value("REFUNDING"))
                .andExpect(jsonPath("$.refunds[0].status").value("IN_FLIGHT"));
    }

    @Test
    void simulateRefundRejectsUnknownOrForeignRefund() throws Exception {
        PaidOrder first = paidOrder("ST-" + shortId());
        PaidOrder second = paidOrder("ST-" + shortId());
        String firstRefund = initiateRefund(first.token(), first.orderNo(), first.itemId(), 1);

        mockMvc.perform(
                        post("/api/v1/demo/cashier/orders/"
                                        + second.orderNo()
                                        + "/refund-success")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"refundId\":\"%s\"}".formatted(firstRefund)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));

        mockMvc.perform(
                        post("/api/v1/demo/cashier/orders/"
                                        + first.orderNo()
                                        + "/refund-success")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"refundId\":\"RF-UNKNOWN\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));

        mockMvc.perform(
                        get("/api/v1/orders/" + first.orderNo())
                                .header("Authorization", "Bearer " + first.token()))
                .andExpect(jsonPath("$.refunds[0].status").value("IN_FLIGHT"));
    }

    @Test
    void traceShowsOutboxAuditAndCallbacksForOrder() throws Exception {
        // Given
        PaidOrder paid = paidOrder("ST-" + shortId());
        String refundId = initiateRefund(paid.token(), paid.orderNo(), paid.itemId(), 1);
        mockMvc.perform(
                        post("/api/v1/demo/cashier/orders/"
                                        + paid.orderNo()
                                        + "/refund-success")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"refundId\":\"%s\"}".formatted(refundId)))
                .andExpect(status().isOk());

        // When / Then
        mockMvc.perform(get("/api/v1/demo/cashier/orders/" + paid.orderNo() + "/trace"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.orderNo").value(paid.orderNo()))
                .andExpect(jsonPath("$.gatewayOutbox[0].taskType").value("REFUND"))
                .andExpect(jsonPath("$.gatewayOutbox[0].status").value("SENT"))
                .andExpect(
                        jsonPath("$.gatewayOutbox[0].payload")
                                .value(containsString(refundId)))
                .andExpect(jsonPath("$.auditOutbox").isNotEmpty())
                .andExpect(jsonPath("$.auditLog").isNotEmpty())
                .andExpect(jsonPath("$.callbacks").isNotEmpty())
                .andExpect(jsonPath("$.callbacks[0].eventType").value("PAY_SUCCESS"))
                .andExpect(jsonPath("$.callbacks[0].processingOutcome").value("PROCESSED"));
    }

    @Test
    void traceReturnsEmptyListsForNewOrder() throws Exception {
        String store = "ST-" + shortId();
        String token = startSession(store);
        String orderNo = "POS-" + shortId();
        createOrder(token, store, orderNo);

        mockMvc.perform(get("/api/v1/demo/cashier/orders/" + orderNo + "/trace"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.gatewayOutbox").isEmpty())
                .andExpect(jsonPath("$.auditOutbox").isEmpty())
                .andExpect(jsonPath("$.auditLog").isEmpty())
                .andExpect(jsonPath("$.callbacks").isEmpty());
    }

    @Test
    void traceUnknownOrderIs404() throws Exception {
        mockMvc.perform(get("/api/v1/demo/cashier/orders/UNKNOWN/trace"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
    }

    @Test
    void cashierPageAndAssetsAreServed() throws Exception {
        mockMvc.perform(get("/cashier.html"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Cashier")))
                .andExpect(content().string(containsString("cashier.js")));
        mockMvc.perform(get("/cashier.js"))
                .andExpect(status().isOk())
                .andExpect(
                        content().string(
                                containsString("/api/v1/demo/cashier/session")));
        mockMvc.perform(get("/qrcode.js"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("QR Code Generator")));
    }

    @Test
    void cashierPageExposesMultiLineOrderForm() throws Exception {
        mockMvc.perform(get("/cashier.html"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Add product")))
                .andExpect(content().string(containsString("order-lines")));
        mockMvc.perform(get("/cashier.js"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("line-sku")))
                .andExpect(content().string(containsString("line-qty")));
    }

    @Test
    void callbackEndpointSimulatesAmountMismatchPayment() throws Exception {
        // Given
        String store = "ST-" + shortId();
        String token = startSession(store);
        String orderNo = "POS-" + shortId();
        createOrder(token, store, orderNo);

        // When
        mockMvc.perform(
                        post("/api/v1/demo/cashier/orders/" + orderNo + "/callbacks")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        "{\"type\":\"PAY_SUCCESS\",\"amountMinor\":1999}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.resultingStatus").value("AMOUNT_MISMATCH"))
                .andExpect(jsonPath("$.outcome").value("PROCESSED"));

        // Then
        mockMvc.perform(
                        get("/api/v1/orders/" + orderNo)
                                .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.status").value("AMOUNT_MISMATCH"));
    }

    @Test
    void callbackEndpointRejectsWrongTransactionIdAndMerchantCallbacks() throws Exception {
        // Given
        String store = "ST-" + shortId();
        String token = startSession(store);
        String orderNo = "POS-" + shortId();
        createOrder(token, store, orderNo);

        // When / Then: wrong channel transaction id
        mockMvc.perform(
                        post("/api/v1/demo/cashier/orders/" + orderNo + "/callbacks")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        "{\"type\":\"PAY_SUCCESS\",\"channelTxId\":\"wrong-tx\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.resultingStatus").value("PAYING"))
                .andExpect(jsonPath("$.outcome").value("ANOMALY"));

        // When / Then: wrong merchant
        mockMvc.perform(
                        post("/api/v1/demo/cashier/orders/" + orderNo + "/callbacks")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        "{\"type\":\"PAY_SUCCESS\",\"merchantId\":\"M-WRONG\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.resultingStatus").value("PAYING"))
                .andExpect(jsonPath("$.outcome").value("ANOMALY"));

        mockMvc.perform(
                        get("/api/v1/orders/" + orderNo)
                                .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.status").value("PAYING"));
    }

    @Test
    void callbackEndpointSimulatesUnknownRefundCallback() throws Exception {
        // Given
        PaidOrder paid = paidOrder("ST-" + shortId());
        String refundId = initiateRefund(paid.token(), paid.orderNo(), paid.itemId(), 1);

        // When
        mockMvc.perform(
                        post("/api/v1/demo/cashier/orders/" + paid.orderNo() + "/callbacks")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        "{\"type\":\"REFUND_CALLBACK_SUCCESS\",\"refundId\":\"RF-UNKNOWN-1\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.resultingStatus").value("REFUNDING"))
                .andExpect(jsonPath("$.outcome").value("ANOMALY"));

        // Then
        mockMvc.perform(
                        get("/api/v1/orders/" + paid.orderNo())
                                .header("Authorization", "Bearer " + paid.token()))
                .andExpect(jsonPath("$.status").value("REFUNDING"))
                .andExpect(jsonPath("$.refunds[0].refundId").value(refundId))
                .andExpect(jsonPath("$.refunds[0].status").value("IN_FLIGHT"));
    }

    @Test
    void callbackEndpointRejectsUnsupportedTypeAndMissingRefundId() throws Exception {
        String store = "ST-" + shortId();
        String token = startSession(store);
        String orderNo = "POS-" + shortId();
        createOrder(token, store, orderNo);

        mockMvc.perform(
                        post("/api/v1/demo/cashier/orders/" + orderNo + "/callbacks")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"type\":\"NOT_A_CALLBACK\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));

        mockMvc.perform(
                        post("/api/v1/demo/cashier/orders/" + orderNo + "/callbacks")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"type\":\"REFUND_CALLBACK_SUCCESS\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
    }

    @Test
    void cashierPageExposesCallbackSimulatorEntries() throws Exception {
        mockMvc.perform(get("/cashier.html"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Gateway callbacks")))
                .andExpect(content().string(containsString("PAY_SUCCESS (amount mismatch)")))
                .andExpect(content().string(containsString("PAY_SUCCESS (wrong txId)")))
                .andExpect(content().string(containsString("PAY_SUCCESS (wrong merchant)")))
                .andExpect(
                        content().string(
                                containsString("REFUND_CALLBACK_SUCCESS (unknown refundId)")));
        mockMvc.perform(get("/cashier.js"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("/callbacks")));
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

    private PaidOrder paidOrder(String store) throws Exception {
        String token = startSession(store);
        String orderNo = "POS-" + shortId();
        createOrder(token, store, orderNo);
        mockMvc.perform(post("/api/v1/demo/cashier/orders/" + orderNo + "/pay-success"))
                .andExpect(status().isOk());
        MvcResult order =
                mockMvc.perform(
                                get("/api/v1/orders/" + orderNo)
                                        .header("Authorization", "Bearer " + token))
                        .andExpect(status().isOk())
                        .andReturn();
        String itemId =
                objectMapper
                        .readTree(order.getResponse().getContentAsString())
                        .at("/items/0/itemId")
                        .asText();
        return new PaidOrder(token, orderNo, itemId);
    }

    private String initiateRefund(String token, String orderNo, String itemId, int qty)
            throws Exception {
        MvcResult refund =
                mockMvc.perform(
                                post("/api/v1/pos/orders/"
                                                + orderNo
                                                + "/items/"
                                                + itemId
                                                + "/refunds")
                                        .header("Authorization", "Bearer " + token)
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(
                                                "{\"qty\":%d,\"reason\":\"DAMAGED\",\"force\":false}"
                                                        .formatted(qty)))
                        .andExpect(status().isAccepted())
                        .andReturn();
        return objectMapper
                .readTree(refund.getResponse().getContentAsString())
                .get("refundId")
                .asText();
    }

    private java.util.List<String> outboxRows(String orderNo) {
        Long orderId =
                jdbc.queryForObject(
                        "SELECT id FROM t_order WHERE order_no = ?", Long.class, orderNo);
        return jdbc.queryForList(
                """
                SELECT CONCAT(task_type, '|', status, '|', payload)
                  FROM t_gateway_outbox
                 WHERE aggregate_type = 'ORDER' AND aggregate_id = ?
                 ORDER BY id
                """,
                String.class,
                Long.toString(orderId));
    }

    private static String shortId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private record PaidOrder(String token, String orderNo, String itemId) {}
}
