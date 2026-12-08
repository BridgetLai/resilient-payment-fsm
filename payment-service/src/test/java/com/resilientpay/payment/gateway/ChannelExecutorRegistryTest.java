package com.resilientpay.payment.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.resilientpay.payment.config.GatewayProperties;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** Verifies the per-channel executor registry: naming, fallback, timeout, saturation, shutdown. */
class ChannelExecutorRegistryTest {

    @Test
    void runsTasksOnAThreadNamedForTheChannel() {
        // Given
        GatewayProperties properties = properties();
        ChannelExecutorRegistry registry = new ChannelExecutorRegistry(properties);
        AtomicReference<String> threadName = new AtomicReference<>();

        try {
            // When
            String result = registry.call("jdpay", () -> {
                threadName.set(Thread.currentThread().getName());
                return "ok";
            });

            // Then
            assertThat(result).isEqualTo("ok");
            assertThat(threadName.get()).contains("jdpay");
        } finally {
            registry.close();
        }
    }

    @Test
    void usesTheDefaultPoolForAnUnconfiguredChannel() {
        // Given
        ChannelExecutorRegistry registry = new ChannelExecutorRegistry(properties());
        AtomicReference<String> threadName = new AtomicReference<>();

        try {
            // When
            registry.call("unknown-channel", () -> {
                threadName.set(Thread.currentThread().getName());
                return "ok";
            });

            // Then
            assertThat(threadName.get()).contains("default");
        } finally {
            registry.close();
        }
    }

    @Test
    void timesOutACallAtTheChannelTimeout() {
        // Given
        GatewayProperties properties = properties();
        ChannelExecutorRegistry registry = new ChannelExecutorRegistry(properties);
        long startedAt = System.nanoTime();

        try {
            // When / Then
            assertThatThrownBy(
                            () ->
                                    registry.call(
                                            "jdpay",
                                            () -> {
                                                sleep(2_000);
                                                return "late";
                                            }))
                    .isInstanceOf(ChannelTimeoutException.class);
            long elapsedMillis =
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);
            assertThat(elapsedMillis).isLessThan(1_000L);
        } finally {
            registry.close();
        }
    }

    @Test
    void rejectsWhenTheRequestQueueIsFull() throws Exception {
        // Given
        GatewayProperties properties = properties();
        properties.setRequestThreads(1);
        properties.setRequestQueue(0);
        ChannelExecutorRegistry registry = new ChannelExecutorRegistry(properties);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService caller = Executors.newSingleThreadExecutor();

        try {
            caller.submit(() ->
                    registry.call("jdpay", () -> {
                        started.countDown();
                        await(release);
                        return "first";
                    }));
            assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();

            // When / Then
            assertThatThrownBy(() -> registry.call("jdpay", () -> "second"))
                    .isInstanceOf(ChannelBusyException.class);
        } finally {
            release.countDown();
            caller.shutdownNow();
            registry.close();
        }
    }

    @Test
    void shutsDownAllPoolsWhenClosed() {
        // Given
        ChannelExecutorRegistry registry = new ChannelExecutorRegistry(properties());
        AtomicReference<Thread> worker = new AtomicReference<>();
        registry.call("jdpay", () -> {
            worker.set(Thread.currentThread());
            return "ok";
        });

        // When
        registry.close();

        // Then
        assertThat(worker.get()).isNotNull();
        assertThat(awaitTermination(worker.get(), 2_000L)).isTrue();
    }

    @Test
    void rejectsInvalidPoolConfiguration() {
        // Given
        GatewayProperties properties = properties();

        // When / Then
        assertThatThrownBy(() -> properties.setRequestThreads(0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> properties.setRequestQueue(-1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> properties.setOutboxThreads(0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> properties.setOutboxQueue(-1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> properties.setCallTimeout(Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static GatewayProperties properties() {
        GatewayProperties properties = new GatewayProperties();
        properties.setDefaultChannel("default");
        properties.setCallTimeout(Duration.ofMillis(200));
        properties.setRequestThreads(2);
        properties.setRequestQueue(4);
        properties.setOutboxThreads(1);
        properties.setOutboxQueue(4);
        Map<String, GatewayProperties.ChannelConfig> channels = new LinkedHashMap<>();
        channels.put("jdpay", new GatewayProperties.ChannelConfig());
        properties.setChannels(channels);
        return properties;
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

    private static boolean awaitTermination(Thread thread, long timeoutMillis) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (thread.isAlive() && System.nanoTime() < deadline) {
            sleep(20);
        }
        return !thread.isAlive();
    }
}
