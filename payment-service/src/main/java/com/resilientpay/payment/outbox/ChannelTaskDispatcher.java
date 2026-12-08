package com.resilientpay.payment.outbox;

import com.resilientpay.payment.gateway.ChannelBusyException;
import com.resilientpay.payment.gateway.ChannelExecutorRegistry;
import com.resilientpay.payment.persistence.entity.OutboxEventEntity;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.function.Consumer;
import java.util.function.Function;
import org.springframework.stereotype.Component;

/**
 * Runs outbox rows per channel: one task per channel on that channel's outbox pool.
 *
 * <p>Rows keep their order inside a channel, channels run in parallel, and a channel whose pool is
 * full is skipped for this sweep without touching its rows — the next sweep retries it. A stuck
 * channel therefore delays only its own rows, never the delivery of another channel.
 */
@Component
public final class ChannelTaskDispatcher implements AutoCloseable {

    private final ChannelExecutorRegistry executors;

    /**
     * Creates the dispatcher on top of the per-channel pools.
     *
     * @param executors channel pool registry
     */
    public ChannelTaskDispatcher(ChannelExecutorRegistry executors) {
        this.executors = Objects.requireNonNull(executors, "executors");
    }

    /**
     * Dispatches rows grouped by channel and waits for every submitted group to finish.
     *
     * @param rows due outbox rows in query order
     * @param channelOf resolves the channel of one row; {@code null} means the default channel
     * @param handler processes one row
     * @return channels whose pool rejected the group; their rows were not processed
     */
    public Set<String> dispatch(
            List<OutboxEventEntity> rows,
            Function<OutboxEventEntity, String> channelOf,
            Consumer<OutboxEventEntity> handler) {
        if (rows == null || rows.isEmpty()) {
            return Set.of();
        }
        Map<String, List<OutboxEventEntity>> byChannel = new LinkedHashMap<>();
        for (OutboxEventEntity row : rows) {
            String channel = channelOf.apply(row);
            String key = channel == null ? "" : channel;
            byChannel.computeIfAbsent(key, ignored -> new ArrayList<>()).add(row);
        }

        Set<String> skipped = new LinkedHashSet<>();
        List<Future<?>> futures = new ArrayList<>();
        for (Map.Entry<String, List<OutboxEventEntity>> group : byChannel.entrySet()) {
            List<OutboxEventEntity> channelRows = group.getValue();
            try {
                futures.add(
                        executors.submit(
                                group.getKey(), () -> channelRows.forEach(handler)));
            } catch (ChannelBusyException ex) {
                skipped.add(group.getKey());
            }
        }

        for (Future<?> future : futures) {
            try {
                future.get();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                break;
            } catch (ExecutionException ex) {
                Throwable cause = ex.getCause();
                if (cause instanceof RuntimeException runtime) {
                    throw runtime;
                }
                throw new IllegalStateException(cause);
            }
        }
        return skipped;
    }

    @Override
    public void close() {
        executors.close();
    }
}
