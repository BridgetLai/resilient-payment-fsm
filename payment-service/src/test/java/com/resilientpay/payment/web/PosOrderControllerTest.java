package com.resilientpay.payment.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.resilientpay.payment.AbstractIntegrationTest;
import com.resilientpay.payment.config.SecurityProperties;
import com.resilientpay.payment.domain.order.OrderState;
import com.resilientpay.payment.domain.refund.RefundStatus;
import com.resilientpay.payment.persistence.OrderFixtures;
import com.resilientpay.payment.persistence.entity.OrderEntity;
import com.resilientpay.payment.persistence.entity.RefundOrderEntity;
import com.resilientpay.payment.persistence.entity.StoreInventoryEntity;
import com.resilientpay.payment.persistence.repository.OrderRepository;
import com.resilientpay.payment.persistence.repository.RefundOrderRepository;
import com.resilientpay.payment.persistence.repository.StoreInventoryRepository;
import com.resilientpay.payment.redis.RedisKeys;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Verifies the POS HTTP contract: create, read, cashier cancel, manager force close, item refund,
 * mismatch resolution, and manual refund resolution.
 */
@AutoConfigureMockMvc
@TestPropertySource(
        properties = {
            "security.manager-token=test-manager",
            "security.rate-limit-requests=10000"
        })
class PosOrderControllerTest extends AbstractIntegrationTest {

    private static final String MERCHANT_ID = "M001";
    private static final String SKU = "SKU-1";
    private static final long ORDER_AMOUNT_MINOR = 12800L;

    @Autowired MockMvc mockMvc;

    @Autowired OrderRepository orders;

    @Autowired RefundOrderRepository refunds;

    @Autowired StoreInventoryRepository storeInventory;

    @Autowired StringRedisTemplate redis;

    @Autowired JdbcTemplate jdbc;

    @Autowired TokenService tokens;

    @Autowired SecurityProperties securityProperties;

    @Autowired ObjectMapper objectMapper;

    private String store;
    private String token;

    @BeforeEach
    void setUp() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        store = "ST" + suffix;
        token =
                tokens.issuePos(
                        MERCHANT_ID, store, "T01", Instant.now().plusSeconds(3600));
        seedStorePool(store);
    }

    @Test
    void createReadCancelFlow() throws Exception {
        // Given
        String orderNo = orderNo();

        // When / Then
        mockMvc.perform(
                        post("/api/v1/pos/orders")
                                .header("Authorization", "Bearer " + token)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(createBody(orderNo)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.orderNo").value(orderNo))
                .andExpect(jsonPath("$.status").value("PAYING"))
                .andExpect(jsonPath("$.amount.currency").value("CNY"))
                .andExpect(jsonPath("$.amount.amountMinor").value(2000))
                .andExpect(jsonPath("$.payment.channelTxId").value("fake-tx-" + orderNo))
                .andExpect(jsonPath("$.duplicate").value(false));

        mockMvc.perform(
                        get("/api/v1/orders/" + orderNo)
                                .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.orderNo").value(orderNo))
                .andExpect(jsonPath("$.storeId").value(store));

        mockMvc.perform(
                        post("/api/v1/pos/orders/" + orderNo + "/cancel")
                                .header("Authorization", "Bearer " + token)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"reason\":\"CUSTOMER_CHANGED_MIND\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CLOSED"));
    }

    @Test
    void duplicateCreateReturnsTheExistingOrder() throws Exception {
        // Given
        String orderNo = orderNo();
        String body = createBody(orderNo);

        // When
        mockMvc.perform(
                        post("/api/v1/pos/orders")
                                .header("Authorization", "Bearer " + token)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(body))
                .andExpect(status().isCreated());
        mockMvc.perform(
                        post("/api/v1/pos/orders")
                                .header("Authorization", "Bearer " + token)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(body))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.duplicate").value(true));
    }

    @Test
    void createWithAnotherStoreInTheBodyIs403() throws Exception {
        mockMvc.perform(
                        post("/api/v1/pos/orders")
                                .header("Authorization", "Bearer " + token)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(createBody(orderNo(), "S-OTHER", "T01")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
    }

    @Test
    void readingAnotherStoreOrderIs404() throws Exception {
        // Given
        OrderEntity order = seedOrder(OrderState.PAID, null);

        // When / Then
        mockMvc.perform(
                        get("/api/v1/orders/" + order.getOrderNo())
                                .header(
                                        "Authorization",
                                        "Bearer "
                                                + tokens.issuePos(
                                                        null,
                                                        "STOTHER",
                                                        "T01",
                                                        Instant.now().plusSeconds(3600))))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
    }

    @Test
    void forceCloseWithoutManagerHeaderIs403() throws Exception {
        // Given
        OrderEntity order = seedOrder(OrderState.PAYING, null);

        // When / Then
        mockMvc.perform(
                        post("/api/v1/pos/orders/" + order.getOrderNo() + "/force-close")
                                .header("Authorization", "Bearer " + token)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"reason\":\"GATEWAY_OUTAGE\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
    }

    @Test
    void managerForceCloseClosesTheOrder() throws Exception {
        // Given
        OrderEntity order = seedOrder(OrderState.PAYING, null);

        // When / Then
        mockMvc.perform(
                        post("/api/v1/pos/orders/" + order.getOrderNo() + "/force-close")
                                .header("Authorization", "Bearer " + token)
                                .header("X-Manager-Override", "test-manager")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"reason\":\"GATEWAY_OUTAGE\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FORCE_CLOSED"));
    }

    @Test
    void itemRefundAcceptedReturns202() throws Exception {
        // Given
        OrderEntity order = seedOrder(OrderState.PAID, ORDER_AMOUNT_MINOR);
        long itemId = order.getItems().get(0).getId();

        // When / Then
        mockMvc.perform(
                        post("/api/v1/pos/orders/"
                                        + order.getOrderNo()
                                        + "/items/"
                                        + itemId
                                        + "/refunds")
                                .header("Authorization", "Bearer " + token)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"qty\":1,\"reason\":\"DAMAGED\",\"force\":false}"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.refundId").isNotEmpty())
                .andExpect(jsonPath("$.status").value("REFUNDING"))
                .andExpect(jsonPath("$.orderStatus").value("REFUNDING"));
    }

    @Test
    void forceCloseAfterPaymentIs422() throws Exception {
        // Given
        OrderEntity order = seedOrder(OrderState.PAID, ORDER_AMOUNT_MINOR);

        // When / Then
        mockMvc.perform(
                        post("/api/v1/pos/orders/" + order.getOrderNo() + "/force-close")
                                .header("Authorization", "Bearer " + token)
                                .header("X-Manager-Override", "test-manager")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"reason\":\"GATEWAY_OUTAGE\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("INVALID_TRANSITION"));
    }

    @Test
    void cancelAfterPaymentIs422() throws Exception {
        // Given
        OrderEntity order = seedOrder(OrderState.PAID, ORDER_AMOUNT_MINOR);

        // When / Then
        mockMvc.perform(
                        post("/api/v1/pos/orders/" + order.getOrderNo() + "/cancel")
                                .header("Authorization", "Bearer " + token)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"reason\":\"CUSTOMER_CHANGED_MIND\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("INVALID_TRANSITION"));
    }

    @Test
    void refundOnAmountMismatchIs422() throws Exception {
        // Given
        OrderEntity order = seedOrder(OrderState.AMOUNT_MISMATCH, 10000L);
        long itemId = order.getItems().get(0).getId();

        // When / Then
        mockMvc.perform(
                        post("/api/v1/pos/orders/"
                                        + order.getOrderNo()
                                        + "/items/"
                                        + itemId
                                        + "/refunds")
                                .header("Authorization", "Bearer " + token)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"qty\":1,\"reason\":\"DAMAGED\",\"force\":false}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("INVALID_TRANSITION"));
    }

    @Test
    void refundDuringCooldownIs409() throws Exception {
        // Given
        OrderEntity order = seedOrder(OrderState.PAID, ORDER_AMOUNT_MINOR);
        long itemId = order.getItems().get(0).getId();
        redis.opsForValue()
                .set(
                        RedisKeys.refundCooldown(order.getId(), itemId, 1),
                        "1",
                        Duration.ofSeconds(10));

        // When / Then
        mockMvc.perform(
                        post("/api/v1/pos/orders/"
                                        + order.getOrderNo()
                                        + "/items/"
                                        + itemId
                                        + "/refunds")
                                .header("Authorization", "Bearer " + token)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"qty\":1,\"reason\":\"DAMAGED\",\"force\":false}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REFUND_COOLDOWN"));
    }

    @Test
    void overRefundIs422() throws Exception {
        // Given
        OrderEntity order = seedOrder(OrderState.PAID, ORDER_AMOUNT_MINOR);
        long itemId = order.getItems().get(0).getId();

        // When / Then
        mockMvc.perform(
                        post("/api/v1/pos/orders/"
                                        + order.getOrderNo()
                                        + "/items/"
                                        + itemId
                                        + "/refunds")
                                .header("Authorization", "Bearer " + token)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"qty\":2,\"reason\":\"DAMAGED\",\"force\":false}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("OVER_REFUND"));
    }

    @Test
    void forcedRefundWithoutManagerIs403() throws Exception {
        // Given
        OrderEntity order = seedOrder(OrderState.PAID, ORDER_AMOUNT_MINOR);
        long itemId = order.getItems().get(0).getId();

        // When / Then
        mockMvc.perform(
                        post("/api/v1/pos/orders/"
                                        + order.getOrderNo()
                                        + "/items/"
                                        + itemId
                                        + "/refunds")
                                .header("Authorization", "Bearer " + token)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"qty\":1,\"reason\":\"DAMAGED\",\"force\":true}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
    }

    @Test
    void resolveMismatchRequiresOpsScopeAndMovesToAbnormalRefund() throws Exception {
        // Given
        OrderEntity order = seedOrder(OrderState.AMOUNT_MISMATCH, 10000L);
        String body = "{\"approvalRef\":\"RISK-1\",\"reason\":\"Confirmed partial payment\"}";

        // When / Then
        mockMvc.perform(
                        post("/api/v1/pos/orders/" + order.getOrderNo() + "/resolve-mismatch")
                                .header("Authorization", "Bearer " + token)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(body))
                .andExpect(status().isForbidden());

        mockMvc.perform(
                        post("/api/v1/pos/orders/" + order.getOrderNo() + "/resolve-mismatch")
                                .header("Authorization", "Bearer " + opsToken())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ABNORMAL_REFUNDING"));
    }

    @Test
    void manualRefundResolutionCompletesTheFullRefund() throws Exception {
        // Given
        OrderEntity order = seedOrder(OrderState.REFUND_MANUAL_REQUIRED, ORDER_AMOUNT_MINOR);
        order.getItems().forEach(item -> item.setRefundableQty(0));
        orders.saveAndFlush(order);
        seedSettledRefund(order);

        // When / Then
        mockMvc.perform(
                        post("/api/v1/pos/orders/"
                                        + order.getOrderNo()
                                        + "/manual-refund-resolution")
                                .header("Authorization", "Bearer " + opsToken())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        """
                                        {"outcome":"REFUND_COMPLETED","note":"Settled in portal"}
                                        """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FULL_REFUNDED"));
    }

    @Test
    void unknownOrderIs404() throws Exception {
        mockMvc.perform(
                        get("/api/v1/orders/NOPE")
                                .header("Authorization", "Bearer " + token))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
    }

    @Test
    void p0_2_merchantComesFromTheTokenNotTheChannelConfiguration() throws Exception {
        // Given
        String orderNo = orderNo();
        String tenantToken =
                tokens.issuePos("TENANT-A", store, "T01", Instant.now().plusSeconds(3600));

        // When
        mockMvc.perform(
                        post("/api/v1/pos/orders")
                                .header("Authorization", "Bearer " + tenantToken)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(createBody(orderNo)))
                .andExpect(status().isCreated());

        // Then
        assertThat(
                        jdbc.queryForObject(
                                "SELECT merchant_id FROM t_order WHERE order_no = ?",
                                String.class,
                                orderNo))
                .isEqualTo("TENANT-A");
        assertThat(
                        jdbc.queryForObject(
                                "SELECT channel_merchant_id FROM t_order WHERE order_no = ?",
                                String.class,
                                orderNo))
                .isEqualTo(MERCHANT_ID);
    }

    @Test
    void p0_1_posTokenCannotSpoofWebTerminalType() throws Exception {
        // Given
        String orderNo = orderNo();

        // When / Then
        mockMvc.perform(
                        post("/api/v1/pos/orders")
                                .header("Authorization", "Bearer " + token)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        createBody(
                                                orderNo, store, "T01", "WEB")))
                .andExpect(status().isForbidden());
    }

    @Test
    void p0_2_sameBasketUnderDifferentMerchantsIsAllowed() throws Exception {
        // Given
        String basketId = "basket-" + UUID.randomUUID().toString().substring(0, 8);
        String tokenA =
                tokens.issuePos("TENANT-A", store, "T01", Instant.now().plusSeconds(3600));
        String tokenB =
                tokens.issuePos("TENANT-B", store, "T01", Instant.now().plusSeconds(3600));

        // When / Then
        mockMvc.perform(
                        post("/api/v1/pos/orders")
                                .header("Authorization", "Bearer " + tokenA)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(createBodyWithBasket(orderNo(), store, "T01", basketId)))
                .andExpect(status().isCreated());
        mockMvc.perform(
                        post("/api/v1/pos/orders")
                                .header("Authorization", "Bearer " + tokenB)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(createBodyWithBasket(orderNo(), store, "T01", basketId)))
                .andExpect(status().isCreated());
    }

    @Test
    void p0_1_webOrderCreatesWithoutRetailContextAndKeepsSkuLines() throws Exception {
        // Given
        String orderNo = orderNo();
        String webToken = tokenWithTerminalType("MERCHANT-W", null, null, "WEB");

        // When / Then
        mockMvc.perform(
                        post("/api/v1/pos/orders")
                                .header("Authorization", "Bearer " + webToken)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        """
                                        {
                                          "orderNo": "%s",
                                          "currency": "CNY",
                                          "items": [{"sku": "%s", "qty": 1}]
                                        }
                                        """
                                                .formatted(orderNo, SKU)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.orderNo").value(orderNo))
                .andExpect(jsonPath("$.terminalType").value("WEB"))
                .andExpect(jsonPath("$.orderLineMode").value("SKU_LINES"));

        assertThat(
                        jdbc.queryForObject(
                                "SELECT merchant_id FROM t_order WHERE order_no = ?",
                                String.class,
                                orderNo))
                .isEqualTo("MERCHANT-W");
        assertThat(
                        jdbc.queryForObject(
                                "SELECT store_id FROM t_order WHERE order_no = ?",
                                String.class,
                                orderNo))
                .isNull();
        assertThat(
                        jdbc.queryForObject(
                                """
                                SELECT COUNT(*)
                                  FROM t_order_item i
                                  JOIN t_order o ON i.order_id = o.id
                                 WHERE o.order_no = ?
                                """,
                                Integer.class,
                                orderNo))
                .isEqualTo(1);
    }

    @Test
    void p0_1_amountOnlyH5OrderCreatesSyntheticAllocationItem() throws Exception {
        // Given
        String orderNo = orderNo();
        String h5Token = tokenWithTerminalType("MERCHANT-H", null, null, "H5");

        // When / Then
        mockMvc.perform(
                        post("/api/v1/pos/orders")
                                .header("Authorization", "Bearer " + h5Token)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        """
                                        {
                                          "orderNo": "%s",
                                          "currency": "CNY",
                                          "amountMinor": 12345,
                                          "description": "platform order"
                                        }
                                        """
                                                .formatted(orderNo)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.terminalType").value("H5"))
                .andExpect(jsonPath("$.orderLineMode").value("AMOUNT_ONLY"))
                .andExpect(jsonPath("$.amount.amountMinor").value(12345));

        Map<String, Object> item =
                jdbc.queryForMap(
                        """
                        SELECT i.sku, i.qty, i.unit_price_minor
                          FROM t_order_item i
                          JOIN t_order o ON i.order_id = o.id
                         WHERE o.order_no = ?
                        """,
                        orderNo);
        assertThat(item.get("sku")).isEqualTo("__ORDER__");
        assertThat(((Number) item.get("qty")).intValue()).isEqualTo(1);
        assertThat(((Number) item.get("unit_price_minor")).longValue()).isEqualTo(12345L);
    }

    @Test
    void p0_1_amountOnlyOrderCreatesNoInventoryReservation() throws Exception {
        // Given
        String orderNo = orderNo();
        String h5Token = tokenWithTerminalType("MERCHANT-H", null, null, "H5");

        // When
        mockMvc.perform(
                        post("/api/v1/pos/orders")
                                .header("Authorization", "Bearer " + h5Token)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        """
                                        {
                                          "orderNo": "%s",
                                          "currency": "CNY",
                                          "amountMinor": 12345
                                        }
                                        """
                                                .formatted(orderNo)))
                .andExpect(status().isCreated());

        // Then
        Long orderId =
                jdbc.queryForObject(
                        "SELECT id FROM t_order WHERE order_no = ?", Long.class, orderNo);
        assertThat(
                        jdbc.queryForObject(
                                "SELECT COUNT(*) FROM t_inventory_reservation WHERE order_id = ?",
                                Integer.class,
                                orderId))
                .isZero();
    }

    @Test
    void p0_2_posOrderDefaultsToPosTerminalTypeAndSkuLines() throws Exception {
        // Given
        String orderNo = orderNo();

        // When
        mockMvc.perform(
                        post("/api/v1/pos/orders")
                                .header("Authorization", "Bearer " + token)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(createBody(orderNo)))
                .andExpect(status().isCreated());

        // Then
        assertThat(
                        jdbc.queryForObject(
                                "SELECT terminal_type FROM t_order WHERE order_no = ?",
                                String.class,
                                orderNo))
                .isEqualTo("POS");
        assertThat(
                        jdbc.queryForObject(
                                "SELECT order_line_mode FROM t_order WHERE order_no = ?",
                                String.class,
                                orderNo))
                .isEqualTo("SKU_LINES");
    }

    private OrderEntity seedOrder(OrderState state, Long paidAmountMinor) {
        OrderEntity order = OrderFixtures.newPayingOrder(orderNo());
        order.setStoreId(store);
        order.setTerminalId("T01");
        order.setStatus(state);
        order.setChannelTxId("tx-" + order.getOrderNo());
        order.setPaidAmountMinor(paidAmountMinor);
        return orders.saveAndFlush(order);
    }

    private void seedSettledRefund(OrderEntity order) {
        RefundOrderEntity refund = new RefundOrderEntity();
        refund.setRefundId("RF-" + order.getOrderNo());
        refund.setOrder(order);
        refund.setAmountMinor(ORDER_AMOUNT_MINOR);
        refund.setSettledAmountMinor(ORDER_AMOUNT_MINOR);
        refund.setRefundedQty(0);
        refund.setStatus(RefundStatus.REFUND_SUCCESS);
        refunds.saveAndFlush(refund);
    }

    private void seedStorePool(String storeId) {
        StoreInventoryEntity pool = new StoreInventoryEntity();
        pool.setStoreId(storeId);
        pool.setSku(SKU);
        pool.setAllocatedQty(100);
        pool.setOnlineHoldQty(0);
        pool.setPosHoldQty(0);
        pool.setSafetyStock(0);
        storeInventory.saveAndFlush(pool);
    }

    private String createBody(String orderNo) {
        return createBody(orderNo, store, "T01");
    }

    private String createBody(String orderNo, String storeId, String terminalId) {
        return """
               {
                 "orderNo": "%s",
                 "storeId": "%s",
                 "terminalId": "%s",
                 "basketId": "basket-%s",
                 "currency": "CNY",
                 "items": [{"sku": "%s", "qty": 2}]
               }
               """
                .formatted(orderNo, storeId, terminalId, orderNo, SKU);
    }

    private String createBody(
            String orderNo, String storeId, String terminalId, String terminalType) {
        return """
               {
                 "orderNo": "%s",
                 "storeId": "%s",
                 "terminalId": "%s",
                 "basketId": "basket-%s",
                 "currency": "CNY",
                 "terminalType": "%s",
                 "items": [{"sku": "%s", "qty": 2}]
               }
               """
                .formatted(orderNo, storeId, terminalId, orderNo, terminalType, SKU);
    }

    private String createBodyWithBasket(
            String orderNo, String storeId, String terminalId, String basketId) {
        return """
               {
                 "orderNo": "%s",
                 "storeId": "%s",
                 "terminalId": "%s",
                 "basketId": "%s",
                 "currency": "CNY",
                 "items": [{"sku": "%s", "qty": 2}]
               }
               """
                .formatted(orderNo, storeId, terminalId, basketId, SKU);
    }

    private String opsToken() {
        return tokens.issueOps(MERCHANT_ID, Instant.now().plusSeconds(3600));
    }

    private String tokenWithTerminalType(
            String merchantId, String storeId, String terminalId, String terminalType)
            throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("type", "pos");
        payload.put("merchantId", merchantId);
        payload.put("storeId", storeId);
        payload.put("terminalId", terminalId);
        payload.put("terminalType", terminalType);
        payload.put("scopes", List.copyOf(TokenService.POS_SCOPES));
        payload.put("exp", Instant.now().plusSeconds(3600).getEpochSecond());

        String json = objectMapper.writeValueAsString(payload);
        Base64.Encoder encoder = Base64.getUrlEncoder().withoutPadding();
        String encoded = encoder.encodeToString(json.getBytes(StandardCharsets.UTF_8));
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(
                new SecretKeySpec(
                        securityProperties.getTokenSecret().getBytes(StandardCharsets.UTF_8),
                        "HmacSHA256"));
        String signature =
                encoder.encodeToString(mac.doFinal(encoded.getBytes(StandardCharsets.UTF_8)));
        return encoded + "." + signature;
    }

    private static String orderNo() {
        return "A1-" + UUID.randomUUID().toString().substring(0, 8);
    }
}
