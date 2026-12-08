package com.resilientpay.payment.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import com.resilientpay.payment.config.GatewayProperties;
import com.resilientpay.payment.gateway.ChannelExecutorRegistry;
import com.resilientpay.payment.persistence.entity.OutboxEventEntity;
import java.time.Duration;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/**
 * Verifies that outbox rows are dispatched per channel, run in parallel across channels, keep
 * their order inside a channel, and are left untouched when a channel's pool rejects the work.
 */
class ChannelTaskDispatcherTest {

    @Test
    void processesChannelsInParallel() throws Exception {
        // Given
        OutboxEventEntity blockedRow = new OutboxEventEntity();
        OutboxEventEntity fastRow = new OutboxEventEntity();
        Map<OutboxEventEntity, String> channels = new IdentityHashMap<>();
        channels.put(blockedRow, "blocked");
        channels.put(fastRow, "fast");
        Function<OutboxEventEntity, String> channelOf = channels::get;
        CountDownLatch blockedStarted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch fastProcessed = new CountDownLatch(1);
        ChannelTaskDispatcher dispatcher = dispatcher(properties());
        ExecutorService caller = Executors.newSingleThreadExecutor();

        try {
            // When
            caller.submit(() ->
                    dispatcher.dispatch(
                            List.of(blockedRow, fastRow),
                            channelOf,
                            row -> {
                                if (row == blockedRow) {
                                    blockedStarted.countDown();
                                    await(release);
                                } else {
                                    fastProcessed.countDown();
                                }
                            }));
            assertThat(blockedStarted.await(2, TimeUnit.SECONDS)).isTrue();

            // Then
            assertThat(fastProcessed.await(2, TimeUnit.SECONDS)).isTrue();
        } finally {
            release.countDown();
            caller.shutdownNow();
            dispatcher.close();
        }
    }

    @Test
    void keepsRowsOfOneChannelInDispatchOrder() {
        // Given
        OutboxEventEntity first = new OutboxEventEntity();
        OutboxEventEntity second = new OutboxEventEntity();
        OutboxEventEntity third = new OutboxEventEntity();
        List<OutboxEventEntity> processed = new CopyOnWriteArrayList<>();
        Map<OutboxEventEntity, String> channels = new IdentityHashMap<>();
        channels.put(first, "jdpay");
        channels.put(second, "jdpay");
        channels.put(third, "jdpay");
        ChannelTaskDispatcher dispatcher = dispatcher(properties());

        try {
            // When
            dispatcher.dispatch(List.of(first, second, third), channels::get, processed::add);

            // Then
            assertThat(processed).containsExactly(first, second, third);
        } finally {
            dispatcher.close();
        }
    }

    @Test
    void skipsAChannelWhoseOutboxPoolIsSaturated() throws Exception {
        // Given
        GatewayProperties properties = properties();
        properties.setOutboxThreads(1);
        properties.setOutboxQueue(0);
        ChannelExecutorRegistry executors = new ChannelExecutorRegistry(properties);
        ChannelTaskDispatcher dispatcher = new ChannelTaskDispatcher(executors);
        CountDownLatch occupied = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        executors.submit("jdpay", () -> {
            occupied.countDown();
            await(release);
        });
        assertThat(occupied.await(2, TimeUnit.SECONDS)).isTrue();
        OutboxEventEntity busyRow = new OutboxEventEntity();
        OutboxEventEntity otherRow = new OutboxEventEntity();
        Map<OutboxEventEntity, String> channels = new IdentityHashMap<>();
        channels.put(busyRow, "jdpay");
        channels.put(otherRow, "wechat");
        List<OutboxEventEntity> processed = new CopyOnWriteArrayList<>();

        try {
            // When
            Set<String> skipped =
                    dispatcher.dispatch(
                            List.of(busyRow, otherRow), channels::get, processed::add);

            // Then
            assertThat(skipped).containsExactly("jdpay");
            assertThat(processed).containsExactly(otherRow);
        } finally {
            release.countDown();
            dispatcher.close();
        }
    }

    @Test
    void usesTheDefaultChannelForAnUnknownRowChannel() {
        // Given
        OutboxEventEntity row = new OutboxEventEntity();
        AtomicBoolean processed = new AtomicBoolean();
        ChannelTaskDispatcher dispatcher = dispatcher(properties());

        try {
            // When
            Set<String> skipped =
                    dispatcher.dispatch(
                            List.of(row), ignored -> "unknown-channel", ignored -> processed.set(true));

            // Then
            assertThat(skipped).isEmpty();
            assertThat(processed).isTrue();
        } finally {
            dispatcher.close();
        }
    }

    private static ChannelTaskDispatcher dispatcher(GatewayProperties properties) {
        return new ChannelTaskDispatcher(new ChannelExecutorRegistry(properties));
    }

    private static GatewayProperties properties() {
        GatewayProperties properties = new GatewayProperties();
        properties.setDefaultChannel("default");
        properties.setCallTimeout(Duration.ofSeconds(2));
        properties.setRequestThreads(2);
        properties.setRequestQueue(4);
        properties.setOutboxThreads(2);
        properties.setOutboxQueue(4);
        Map<String, GatewayProperties.ChannelConfig> channels = new LinkedHashMap<>();
        channels.put("blocked", new GatewayProperties.ChannelConfig());
        channels.put("fast", new GatewayProperties.ChannelConfig());
        channels.put("jdpay", new GatewayProperties.ChannelConfig());
        channels.put("wechat", new GatewayProperties.ChannelConfig());
        properties.setChannels(channels);
        return properties;
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
