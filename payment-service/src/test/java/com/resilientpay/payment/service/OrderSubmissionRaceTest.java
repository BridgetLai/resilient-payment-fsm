package com.resilientpay.payment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

import com.resilientpay.payment.AbstractIntegrationTest;
import com.resilientpay.payment.domain.order.OrderState;
import com.resilientpay.payment.gateway.FakePaymentGateway;
import com.resilientpay.payment.gateway.GatewayCloseResult.CloseOutcome;
import com.resilientpay.payment.gateway.GatewayInitiationResult;
import com.resilientpay.payment.gateway.GatewayPaymentObservation;
import com.resilientpay.payment.gateway.PaymentGatewayClient;
import com.resilientpay.payment.persistence.entity.StoreInventoryEntity;
import com.resilientpay.payment.persistence.repository.StoreInventoryRepository;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Verifies that an order closing while its payment code is being issued cannot receive a channel
 * transaction id or a QR code.
 */
class OrderSubmissionRaceTest extends AbstractIntegrationTest {

    @Autowired OrderService orderService;

    @Autowired StoreInventoryRepository storeInventory;

    @Autowired FakePaymentGateway fakeGateway;

    @Autowired JdbcTemplate jdbc;

    @Autowired TestAlertSink alerts;

    @SpyBean PaymentGatewayClient gatewayClient;

    private String store;
    private String basket;
    private String orderNo;

    @BeforeEach
    void setUp() {
        String suffix = UUID.randomUUID().toString();
        store = "S-" + suffix;
        basket = "basket-" + suffix;
        orderNo = "A1-" + suffix;
        fakeGateway.reset();
        alerts.clear();
        seedPool("SKU-1", 10);
    }

    @Test
    void preQr_orderClosedDuringSubmissionReturnsNoQrAndClosesTheGateway() {
        // Given
        closeOrderDuringInitiation();

        // When
        var result = orderService.createWithDetails(command());

        // Then
        assertThat(result.qrCode()).isNull();
        assertThat(result.order().status()).isEqualTo(OrderState.CLOSED);
        assertThat(result.order().channelTxId()).isNull();
        assertThat(fakeGateway.closeCalls()).isEqualTo(1);
    }

    @Test
    void preQr_concurrentSubmissionKeepsTheQrAndDoesNotCloseTheGateway() {
        // Given
        doAnswer(
                        invocation -> {
                            GatewayInitiationResult result =
                                    (GatewayInitiationResult) invocation.callRealMethod();
                            jdbc.update(
                                    "UPDATE t_order SET channel_tx_id = ? WHERE order_no = ?",
                                    result.channelTxId(),
                                    orderNo);
                            return result;
                        })
                .when(gatewayClient)
                .initiatePayment(any());

        // When
        var result = orderService.createWithDetails(command());

        // Then
        assertThat(result.qrCode()).isNotBlank();
        assertThat(result.order().status()).isEqualTo(OrderState.PAYING);
        assertThat(result.order().channelTxId()).isEqualTo("fake-tx-" + orderNo);
        assertThat(fakeGateway.closeCalls()).isZero();
    }

    @Test
    void preQr_orderClosedDuringDuplicateSubmissionReturnsNoQr() {
        // Given
        orderService.createWithDetails(command());
        closeOrderDuringInitiation();

        // When
        var result = orderService.createWithDetails(command());

        // Then
        assertThat(result.qrCode()).isNull();
        assertThat(result.order().status()).isEqualTo(OrderState.CLOSED);
        assertThat(fakeGateway.closeCalls()).isEqualTo(1);
    }

    @Test
    void preQr_ambiguousCloseAfterRejectedAttachRaisesCloseFailedAlert() {
        // Given
        closeOrderDuringInitiation();
        fakeGateway.scriptClose(orderNo, CloseOutcome.NEEDS_QUERY);

        // When
        orderService.createWithDetails(command());

        // Then
        assertThat(alerts.contains("PAYMENT_CODE_CLOSE_FAILED")).isTrue();
    }

    @Test
    void preQr_paymentArrivesDuringRejectedAttachRaisesAlreadyPaidAlert() {
        // Given
        closeOrderDuringInitiation();
        fakeGateway.scriptClose(
                orderNo,
                CloseOutcome.ALREADY_PAID,
                GatewayPaymentObservation.paid(
                        orderNo, "fake-tx-" + orderNo, 100L, "M001", "CNY", Instant.now()));

        // When
        orderService.createWithDetails(command());

        // Then
        assertThat(alerts.contains("PAYMENT_CODE_ALREADY_PAID")).isTrue();
    }

    private void closeOrderDuringInitiation() {
        doAnswer(
                        invocation -> {
                            GatewayInitiationResult result =
                                    (GatewayInitiationResult) invocation.callRealMethod();
                            jdbc.update(
                                    "UPDATE t_order SET status = 'CLOSED' WHERE order_no = ?",
                                    orderNo);
                            return result;
                        })
                .when(gatewayClient)
                .initiatePayment(any());
    }

    private OrderCommand command() {
        return new OrderCommand(
                orderNo,
                store,
                "T01",
                basket,
                "CNY",
                List.of(new ItemCommand("SKU-1", 1)),
                "cashier-1");
    }

    private void seedPool(String sku, int allocatedQty) {
        StoreInventoryEntity pool = new StoreInventoryEntity();
        pool.setStoreId(store);
        pool.setSku(sku);
        pool.setAllocatedQty(allocatedQty);
        pool.setOnlineHoldQty(0);
        pool.setPosHoldQty(0);
        pool.setSafetyStock(0);
        storeInventory.saveAndFlush(pool);
    }

    @TestConfiguration
    static class AlertTestConfiguration {

        @Bean
        @Primary
        TestAlertSink testAlertSink() {
            return new TestAlertSink();
        }
    }
}
