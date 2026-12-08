package com.resilientpay.payment.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.resilientpay.payment.config.GatewayProperties;
import com.resilientpay.payment.persistence.OrderFixtures;
import com.resilientpay.payment.persistence.entity.OrderEntity;
import com.resilientpay.payment.persistence.repository.OrderRepository;
import com.resilientpay.payment.persistence.repository.RefundOrderRepository;
import com.resilientpay.payment.service.GatewayUnavailableException;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** Verifies that the router selects a channel adapter from the order's channel. */
class PaymentGatewayRouterTest {

    @Test
    void routesToTheAdapterForTheOrderChannel() {
        // Given
        StubAdapter jdpay = new StubAdapter("jdpay");
        StubAdapter wechat = new StubAdapter("wechat");
        OrderRepository orders = mock(OrderRepository.class);
        when(orders.findByOrderNo("A1")).thenReturn(Optional.of(order("A1", "jdpay")));
        GatewayProperties properties = new GatewayProperties();
        PaymentGatewayRouter router =
                new PaymentGatewayRouter(
                        List.of(jdpay, wechat),
                        orders,
                        mock(RefundOrderRepository.class),
                        properties,
                        new ChannelExecutorRegistry(properties));

        // When
        GatewayPaymentObservation observation = router.queryPayment("A1");

        // Then
        assertThat(observation.orderNo()).isEqualTo("A1");
        assertThat(jdpay.queryCalls).isEqualTo(1);
        assertThat(wechat.queryCalls).isZero();
    }

    @Test
    void usesTheDefaultAdapterForAnUnconfiguredChannel() {
        // Given
        StubAdapter fallback = new StubAdapter("default");
        OrderRepository orders = mock(OrderRepository.class);
        when(orders.findByOrderNo("A1")).thenReturn(Optional.of(order("A1", "unknown")));
        GatewayProperties properties = new GatewayProperties();
        PaymentGatewayRouter router =
                new PaymentGatewayRouter(
                        List.of(fallback),
                        orders,
                        mock(RefundOrderRepository.class),
                        properties,
                        new ChannelExecutorRegistry(properties));

        // When
        router.queryPayment("A1");

        // Then
        assertThat(fallback.queryCalls).isEqualTo(1);
    }

    @Test
    void rejectsAChannelWithoutAnAdapterAndWithoutDefault() {
        // Given
        StubAdapter jdpay = new StubAdapter("jdpay");
        OrderRepository orders = mock(OrderRepository.class);
        when(orders.findByOrderNo("A1")).thenReturn(Optional.of(order("A1", "crypto")));
        GatewayProperties properties = new GatewayProperties();
        PaymentGatewayRouter router =
                new PaymentGatewayRouter(
                        List.of(jdpay),
                        orders,
                        mock(RefundOrderRepository.class),
                        properties,
                        new ChannelExecutorRegistry(properties));

        // When / Then
        assertThatThrownBy(() -> router.queryPayment("A1"))
                .isInstanceOf(GatewayUnavailableException.class);
    }

    private static OrderEntity order(String orderNo, String channel) {
        OrderEntity order = OrderFixtures.newPayingOrder(orderNo);
        order.setChannel(channel);
        return order;
    }

    private static final class StubAdapter implements PaymentGatewayAdapter {

        private final String channel;
        private int queryCalls;

        private StubAdapter(String channel) {
            this.channel = channel;
        }

        @Override
        public String channel() {
            return channel;
        }

        @Override
        public GatewayInitiationResult initiatePayment(InitiatePaymentCommand command) {
            return GatewayInitiationResult.retryable("NOT_USED");
        }

        @Override
        public GatewayPaymentObservation queryPayment(String orderNo) {
            queryCalls++;
            return GatewayPaymentObservation.unpaid(orderNo);
        }

        @Override
        public GatewayCloseResult closeOrder(String orderNo) {
            return GatewayCloseResult.closed();
        }

        @Override
        public GatewayRefundResult refund(RefundCommand command) {
            return GatewayRefundResult.accepted();
        }

        @Override
        public GatewayRefundObservation queryRefund(String refundId) {
            return GatewayRefundObservation.notFound(refundId);
        }
    }
}
