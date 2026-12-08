package com.resilientpay.payment.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.resilientpay.payment.persistence.entity.OutboxEventEntity;
import com.resilientpay.payment.persistence.mapper.OutboxMapper;
import com.resilientpay.payment.persistence.mapper.OutboxMapper.OutboxEventSnapshot;
import com.resilientpay.payment.persistence.repository.OutboxEventRepository;
import java.time.Instant;
import java.util.Objects;
import org.springframework.stereotype.Service;

/**
 * Persists gateway outbox tasks in the caller's business transaction.
 *
 * <p>Task payloads are serialized at enqueue time. The delayed {@code nextRetryAt} keeps a new row
 * out of the sweeper until the after-commit channel has had its first attempt.
 */
@Service
public class OutboxService {

    private static final String PENDING = "PENDING";

    private final OutboxEventRepository outbox;
    private final OutboxMapper mapper;
    private final ObjectMapper objectMapper;

    public OutboxService(
            OutboxEventRepository outbox, OutboxMapper mapper, ObjectMapper objectMapper) {
        this.outbox = Objects.requireNonNull(outbox, "outbox");
        this.mapper = Objects.requireNonNull(mapper, "mapper");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
    }

    /**
     * Persists one pending outbox task.
     *
     * @param aggregateType aggregate type, for example {@code ORDER}
     * @param aggregateId aggregate identifier
     * @param taskType task type, for example {@code REFUND}
     * @param payload payload object, or pre-serialized JSON text
     * @param nextRetryAt earliest sweep time
     * @return generated outbox row identifier
     */
    public long enqueue(
            String aggregateType,
            long aggregateId,
            String taskType,
            Object payload,
            Instant nextRetryAt) {
        requireText(aggregateType, "aggregateType");
        requireText(taskType, "taskType");
        Objects.requireNonNull(payload, "payload");
        Objects.requireNonNull(nextRetryAt, "nextRetryAt");

        OutboxEventEntity row = new OutboxEventEntity();
        row.setAggregateType(aggregateType);
        row.setAggregateId(Long.toString(aggregateId));
        row.setTaskType(taskType);
        row.setPayload(serialize(payload));
        row.setStatus(PENDING);
        row.setRetryCount(0);
        row.setNextRetryAt(nextRetryAt);
        outbox.saveAndFlush(row);
        return Objects.requireNonNull(row.getId(), "outbox id");
    }

    /**
     * Returns an immutable snapshot of one outbox row.
     *
     * @param id outbox row identifier
     * @return the current row
     * @throws IllegalArgumentException when the row does not exist
     */
    public OutboxEventSnapshot get(long id) {
        return mapper.toSnapshot(getEntity(id));
    }

    /**
     * Returns the managed entity for one outbox row.
     *
     * @param id outbox row identifier
     * @return the current row
     * @throws IllegalArgumentException when the row does not exist
     */
    public OutboxEventEntity getEntity(long id) {
        return outbox.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Unknown outbox row: " + id));
    }

    private String serialize(Object payload) {
        if (payload instanceof String text) {
            return text;
        }
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Could not serialize outbox payload", ex);
        }
    }

    private static void requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " must not be blank");
        }
    }
}
