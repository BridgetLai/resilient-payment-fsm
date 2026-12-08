package com.resilientpay.payment.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.resilientpay.payment.config.GatewayProperties;
import com.resilientpay.payment.domain.order.ObservationStatus;
import com.resilientpay.payment.persistence.OrderFixtures;
import com.resilientpay.payment.persistence.entity.OrderEntity;
import com.resilientpay.payment.persistence.repository.OrderRepository;
import com.resilientpay.payment.persistence.repository.RefundOrderRepository;
import com.resilientpay.payment.service.GatewayUnavailableException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/**
 * Verifies that a slow or saturated channel cannot delay calls to another channel, and that a
 * channel timeout is normalised into the gateway contract instead of propagating an exception.
 */
class PaymentGatewayRouterChannelIsolationTest {

    private static final long FAST_BOUND_MILLIS = 900L;

    @Test
    void returnsAnUnreachableObservationWhenQueryTimesOut() {
        // Given
        StubAdapter slow = new StubAdapter("slow");
        slow.query = orderNo -> {
            sleep(2_000);
            return GatewayPaymentObservation.unpaid(orderNo);
        };
        PaymentGatewayRouter router = router(slow, properties());

        // When
        long startedAt = System.nanoTime();
        GatewayPaymentObservation observation = router.queryPayment("A1");

        // Then
        assertThat(observation.status()).isEqualTo(ObservationStatus.UNREACHABLE);
        assertThat(elapsedMillis(startedAt)).isLessThan(FAST_BOUND_MILLIS);
    }

    @Test
    void returnsARetryableCloseFailureWhenCloseTimesOut() {
        // Given
        StubAdapter slow = new StubAdapter("slow");
        slow.close = orderNo -> {
            sleep(2_000);
            return GatewayCloseResult.closed();
        };
        PaymentGatewayRouter router = router(slow, properties());

        // When
        GatewayCloseResult result = router.closeOrder("A1");

        // Then
        assertThat(result.outcome())
                .isEqualTo(GatewayCloseResult.CloseOutcome.RETRYABLE_FAILURE);
    }

    @Test
    void returnsARetryableRefundWhenRefundTimesOut() {
        // Given
        StubAdapter slow = new StubAdapter("slow");
        slow.refund = command -> {
            sleep(2_000);
            return GatewayRefundResult.accepted();
        };
        PaymentGatewayRouter router = router(slow, properties());

        // When
        GatewayRefundResult result =
                router.refund(new RefundCommand("A1", "R1", 100L, "CNY"));

        // Then
        assertThat(result.acceptance())
                .isEqualTo(GatewayRefundResult.RefundAcceptance.RETRYABLE_FAILURE);
    }

    @Test
    void throwsGatewayUnavailableWhenInitiationTimesOut() {
        // Given
        StubAdapter slow = new StubAdapter("slow");
        slow.initiate = command -> {
            sleep(2_000);
            return GatewayInitiationResult.retryable("LATE");
        };
        PaymentGatewayRouter router = router(slow, properties());

        // When / Then
        assertThatThrownBy(
                        () ->
                                router.initiatePayment(
                                        new InitiatePaymentCommand("A1", 100L, "CNY")))
                .isInstanceOf(GatewayUnavailableException.class);
    }

    @Test
    void returnsAnUnreachableRefundObservationWhenRefundQueryTimesOut() {
        // Given
        StubAdapter fallback = new StubAdapter("default");
        fallback.refundQuery = refundId -> {
            sleep(2_000);
            return GatewayRefundObservation.notFound(refundId);
        };
        PaymentGatewayRouter router = router(fallback, properties());

        // When
        GatewayRefundObservation observation = router.queryRefund("R1");

        // Then
        assertThat(observation.status())
                .isEqualTo(GatewayRefundObservation.RefundObservationStatus.UNREACHABLE);
    }

    @Test
    void keepsOtherChannelsFastWhileOneChannelBlocks() throws Exception {
        // Given
        CountDownLatch blockedStarted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        StubAdapter blocked = new StubAdapter("blocked");
        blocked.query = orderNo -> {
            blockedStarted.countDown();
            await(release);
            return GatewayPaymentObservation.unpaid(orderNo);
        };
        StubAdapter fast = new StubAdapter("fast");
        PaymentGatewayRouter router = router(blocked, fast, properties());
        ExecutorService blockedCaller = Executors.newSingleThreadExecutor();

        try {
            blockedCaller.submit(() -> router.queryPayment("A1"));
            assertThat(blockedStarted.await(2, TimeUnit.SECONDS)).isTrue();

            // When
            long startedAt = System.nanoTime();
            GatewayPaymentObservation observation = router.queryPayment("B1");

            // Then
            assertThat(observation.status()).isEqualTo(ObservationStatus.UNPAID);
            assertThat(elapsedMillis(startedAt)).isLessThan(FAST_BOUND_MILLIS);
        } finally {
            release.countDown();
            blockedCaller.shutdownNow();
        }
    }

    @Test
    void mapsAFullChannelPoolToAnUnreachableObservation() throws Exception {
        // Given
        GatewayProperties properties = properties();
        properties.setRequestThreads(1);
        properties.setRequestQueue(0);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        StubAdapter saturated = new StubAdapter("slow");
        saturated.query = orderNo -> {
            started.countDown();
            await(release);
            return GatewayPaymentObservation.unpaid(orderNo);
        };
        PaymentGatewayRouter router = router(saturated, properties);
        ExecutorService firstCaller = Executors.newSingleThreadExecutor();

        try {
            firstCaller.submit(() -> router.queryPayment("A1"));
            assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();

            // When
            long startedAt = System.nanoTime();
            GatewayPaymentObservation observation = router.queryPayment("A2");

            // Then
            assertThat(observation.status()).isEqualTo(ObservationStatus.UNREACHABLE);
            assertThat(elapsedMillis(startedAt)).isLessThan(FAST_BOUND_MILLIS);
        } finally {
            release.countDown();
            firstCaller.shutdownNow();
        }
    }

    private static PaymentGatewayRouter router(
            StubAdapter adapter, GatewayProperties properties) {
        return router(adapter, new StubAdapter("default"), properties);
    }

    private static PaymentGatewayRouter router(
            StubAdapter adapter, StubAdapter fallback, GatewayProperties properties) {
        OrderRepository orders = mock(OrderRepository.class);
        when(orders.findByOrderNo("A1")).thenReturn(Optional.of(order("A1", adapter.channel())));
        when(orders.findByOrderNo("A2")).thenReturn(Optional.of(order("A2", adapter.channel())));
        when(orders.findByOrderNo("B1")).thenReturn(Optional.of(order("B1", fallback.channel())));
        ChannelExecutorRegistry executors = new ChannelExecutorRegistry(properties);
        List<PaymentGatewayAdapter> adapters =
                adapter.channel().equals(fallback.channel())
                        ? List.of(adapter)
                        : List.of(adapter, fallback);
        return new PaymentGatewayRouter(
                adapters,
                orders,
                mock(RefundOrderRepository.class),
                properties,
                executors);
    }

    private static GatewayProperties properties() {
        GatewayProperties properties = new GatewayProperties();
        properties.setDefaultChannel("default");
        properties.setCallTimeout(Duration.ofMillis(150));
        properties.setRequestThreads(2);
        properties.setRequestQueue(4);
        properties.setOutboxThreads(1);
        properties.setOutboxQueue(4);
        Map<String, GatewayProperties.ChannelConfig> channels = new LinkedHashMap<>();
        GatewayProperties.ChannelConfig slow = new GatewayProperties.ChannelConfig();
        slow.setCallTimeout(Duration.ofMillis(150));
        channels.put("slow", slow);
        GatewayProperties.ChannelConfig fast = new GatewayProperties.ChannelConfig();
        fast.setRequestThreads(2);
        channels.put("fast", fast);
        channels.put("blocked", new GatewayProperties.ChannelConfig());
        properties.setChannels(channels);
        return properties;
    }

    private static OrderEntity order(String orderNo, String channel) {
        OrderEntity order = OrderFixtures.newPayingOrder(orderNo);
        order.setChannel(channel);
        return order;
    }

    private static long elapsedMillis(long startedAt) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    /** Adapter whose blocking behaviour each test scripts through the functional fields. */
    private static final class StubAdapter implements PaymentGatewayAdapter {

        private final String channel;

        private java.util.function.Function<String, GatewayInitiationResult> initiate =
                orderNo -> GatewayInitiationResult.retryable("NOT_USED");
        private java.util.function.Function<String, GatewayPaymentObservation> query =
                GatewayPaymentObservation::unpaid;
        private java.util.function.Function<String, GatewayCloseResult> close =
                orderNo -> GatewayCloseResult.closed();
        private java.util.function.Function<RefundCommand, GatewayRefundResult> refund =
                command -> GatewayRefundResult.accepted();
        private java.util.function.Function<String, GatewayRefundObservation> refundQuery =
                GatewayRefundObservation::notFound;

        private StubAdapter(String channel) {
            this.channel = channel;
        }

        @Override
        public String channel() {
            return channel;
        }

        @Override
        public GatewayInitiationResult initiatePayment(InitiatePaymentCommand command) {
            return initiate.apply(command.orderNo());
        }

        @Override
        public GatewayPaymentObservation queryPayment(String orderNo) {
            return query.apply(orderNo);
        }

        @Override
        public GatewayCloseResult closeOrder(String orderNo) {
            return close.apply(orderNo);
        }

        @Override
        public GatewayRefundResult refund(RefundCommand command) {
            return refund.apply(command);
        }

        @Override
        public GatewayRefundObservation queryRefund(String refundId) {
            return refundQuery.apply(refundId);
        }
    }
}
