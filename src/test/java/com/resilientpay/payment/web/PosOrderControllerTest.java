package com.resilientpay.payment.web;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.resilientpay.payment.AbstractIntegrationTest;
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
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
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

    @Autowired TokenService tokens;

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

    private String opsToken() {
        return tokens.issueOps(MERCHANT_ID, Instant.now().plusSeconds(3600));
    }

    private static String orderNo() {
        return "A1-" + UUID.randomUUID().toString().substring(0, 8);
    }
}
