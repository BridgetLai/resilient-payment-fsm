package com.resilientpay.payment.gateway;

import com.resilientpay.payment.config.GatewayProperties;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.springframework.stereotype.Component;

/**
 * Owns one bounded request pool and one bounded outbox pool per payment channel.
 *
 * <p>A slow or hanging channel can only occupy its own threads and queue. Calls are rejected with
 * {@link ChannelBusyException} and bounded by {@link ChannelTimeoutException} instead of running
 * on the caller's thread, so the web layer and the outbox scheduler keep serving other channels.
 * Unknown channels fall back to the default channel's pools.
 */
@Component
public final class ChannelExecutorRegistry implements AutoCloseable {

    private static final long KEEP_ALIVE_MILLIS = 0L;

    private final Map<String, ChannelPools> poolsByChannel;
    private final ChannelPools defaultPools;

    /**
     * Creates pools for every configured channel plus the default channel.
     *
     * @param properties gateway configuration; per-channel values fall back to top-level defaults
     */
    public ChannelExecutorRegistry(GatewayProperties properties) {
        Objects.requireNonNull(properties, "properties");
        Map<String, ChannelPools> built = new LinkedHashMap<>();
        for (String channel : properties.getChannels().keySet()) {
            built.put(channel, poolsFor(properties, channel));
        }
        String defaultChannel = properties.getDefaultChannel();
        ChannelPools fallback = built.get(defaultChannel);
        if (fallback == null) {
            fallback = poolsFor(properties, defaultChannel);
        }
        this.poolsByChannel = Map.copyOf(built);
        this.defaultPools = fallback;
    }

    /**
     * Runs a gateway call on the channel's request pool and waits up to its call timeout.
     *
     * @param channel channel code
     * @param task blocking gateway call
     * @param <T> result type
     * @return the call result
     * @throws ChannelTimeoutException when the call exceeds the channel timeout
     * @throws ChannelBusyException when the pool and queue are full
     */
    public <T> T call(String channel, Supplier<T> task) {
        Objects.requireNonNull(task, "task");
        ChannelPools pools = poolsFor(channel);
        Future<T> future;
        try {
            future = pools.request().submit(task::get);
        } catch (RejectedExecutionException ex) {
            throw new ChannelBusyException(channel, ex);
        }
        try {
            return future.get(pools.callTimeout().toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException ex) {
            future.cancel(true);
            throw new ChannelTimeoutException(channel);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            future.cancel(true);
            throw new ChannelTimeoutException(channel);
        } catch (ExecutionException ex) {
            throw rethrow(ex.getCause());
        }
    }

    /**
     * Queues a background task on the channel's outbox pool without waiting for it.
     *
     * @param channel channel code
     * @param task background task
     * @return handle for the submitted task
     * @throws ChannelBusyException when the outbox pool and queue are full
     */
    public Future<?> submit(String channel, Runnable task) {
        Objects.requireNonNull(task, "task");
        try {
            return poolsFor(channel).outbox().submit(task);
        } catch (RejectedExecutionException ex) {
            throw new ChannelBusyException(channel, ex);
        }
    }

    @Override
    public void close() {
        Set<ThreadPoolExecutor> all = new LinkedHashSet<>();
        for (ChannelPools pools : poolsByChannel.values()) {
            all.add(pools.request());
            all.add(pools.outbox());
        }
        all.add(defaultPools.request());
        all.add(defaultPools.outbox());
        for (ThreadPoolExecutor executor : all) {
            executor.shutdownNow();
        }
    }

    private ChannelPools poolsFor(String channel) {
        return poolsByChannel.getOrDefault(channel, defaultPools);
    }

    private static ChannelPools poolsFor(GatewayProperties properties, String channel) {
        GatewayProperties.ChannelConfig config = properties.channel(channel);
        ThreadPoolExecutor request =
                pool(
                        config.getRequestThreads(),
                        config.getRequestQueue(),
                        "gateway-" + channel + "-request-");
        ThreadPoolExecutor outbox =
                pool(
                        config.getOutboxThreads(),
                        config.getOutboxQueue(),
                        "gateway-" + channel + "-outbox-");
        return new ChannelPools(request, outbox, config.getCallTimeout());
    }

    private static ThreadPoolExecutor pool(int threads, int queueCapacity, String namePrefix) {
        // A zero-capacity queue means "hand the work straight to a worker or reject it", which is
        // what SynchronousQueue gives; ArrayBlockingQueue rejects a zero capacity outright.
        BlockingQueue<Runnable> queue =
                queueCapacity == 0
                        ? new SynchronousQueue<>()
                        : new ArrayBlockingQueue<>(queueCapacity);
        ThreadPoolExecutor executor =
                new ThreadPoolExecutor(
                        threads,
                        threads,
                        KEEP_ALIVE_MILLIS,
                        TimeUnit.MILLISECONDS,
                        queue,
                        threadFactory(namePrefix),
                        new ThreadPoolExecutor.AbortPolicy());
        executor.allowCoreThreadTimeOut(false);
        return executor;
    }

    private static ThreadFactory threadFactory(String namePrefix) {
        AtomicInteger sequence = new AtomicInteger();
        return task -> {
            Thread thread = new Thread(task, namePrefix + sequence.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
    }

    private static RuntimeException rethrow(Throwable cause) {
        if (cause instanceof RuntimeException runtime) {
            return runtime;
        }
        if (cause instanceof Error error) {
            throw error;
        }
        return new IllegalStateException(cause);
    }

    private record ChannelPools(
            ThreadPoolExecutor request, ThreadPoolExecutor outbox, Duration callTimeout) {}
}
