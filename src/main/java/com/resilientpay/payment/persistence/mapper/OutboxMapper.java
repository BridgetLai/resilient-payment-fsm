package com.resilientpay.payment.persistence.mapper;

import com.resilientpay.payment.persistence.entity.OutboxEventEntity;
import java.time.Instant;
import org.springframework.stereotype.Component;

/**
 * Converts an outbox row into a persistence-edge snapshot.
 *
 * <p>The payload is exposed as the stored JSON text; deserialisation belongs to the outbox
 * processor that understands the task type.
 */
@Component
public class OutboxMapper {

    /**
     * Maps an outbox entity to a domain snapshot.
     *
     * @param entity persistence outbox row
     * @return immutable outbox snapshot
     */
    public OutboxEventSnapshot toSnapshot(OutboxEventEntity entity) {
        return new OutboxEventSnapshot(
                entity.getId() == null ? 0L : entity.getId(),
                entity.getAggregateType(),
                entity.getAggregateId(),
                entity.getTaskType(),
                entity.getPayload(),
                entity.getStatus(),
                entity.getRetryCount(),
                entity.getNextRetryAt(),
                entity.getLastError(),
                entity.getVersion());
    }

    /**
     * Immutable view of an outbox row at the persistence edge.
     *
     * @param id outbox row identifier
     * @param aggregateType aggregate type
     * @param aggregateId aggregate identifier
     * @param taskType task type
     * @param payload JSON payload text
     * @param status delivery status
     * @param retryCount number of failed attempts
     * @param nextRetryAt earliest next attempt
     * @param lastError last delivery error, or {@code null}
     * @param version optimistic locking version
     */
    public record OutboxEventSnapshot(
            long id,
            String aggregateType,
            String aggregateId,
            String taskType,
            String payload,
            String status,
            int retryCount,
            Instant nextRetryAt,
            String lastError,
            long version) {}
}
