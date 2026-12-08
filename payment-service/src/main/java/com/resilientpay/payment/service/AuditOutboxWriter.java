package com.resilientpay.payment.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Writes the durable audit intent for an accepted business decision.
 *
 * <p>This writer runs in the caller's business transaction. If the outbox insert fails, the caller
 * rolls back: the audit intent is part of the business commit. Materialisation into
 * {@code t_audit_log} is performed asynchronously by {@link AuditOutboxRelay}.
 */
@Service
public class AuditOutboxWriter {

    private static final Logger log = LoggerFactory.getLogger(AuditOutboxWriter.class);
    private static final int SCHEMA_VERSION = 1;

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final AuditOutboxRelay relay;
    private final Clock clock;

    public AuditOutboxWriter(
            JdbcTemplate jdbc,
            ObjectMapper objectMapper,
            AuditOutboxRelay relay,
            Clock clock) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
        this.relay = Objects.requireNonNull(relay, "relay");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * Writes one pending audit outbox row in the caller's transaction.
     *
     * @param event accepted business audit event
     * @return generated audit event identifier
     * @throws IllegalArgumentException when a required field is missing
     * @throws IllegalStateException when the envelope cannot be serialised
     */
    @Transactional
    public String recordAccepted(AuditEvent event) {
        Objects.requireNonNull(event, "event");
        requireText(event.aggregateType(), "aggregateType");
        requireText(event.aggregateId(), "aggregateId");
        requireText(event.event(), "event");
        requireText(event.outcome(), "outcome");
        Objects.requireNonNull(event.occurredAt(), "occurredAt");

        String eventId = UUID.randomUUID().toString();
        String payload = serialize(envelope(eventId, event));
        jdbc.update(
                """
                INSERT INTO t_audit_outbox
                    (event_id, aggregate_type, aggregate_id, event_type, occurred_at, actor,
                     payload, status, retry_count, next_retry_at, version)
                VALUES (?, ?, ?, ?, ?, ?, ?, 'PENDING', 0, ?, 0)
                """,
                eventId,
                event.aggregateType(),
                event.aggregateId(),
                event.event(),
                utcTimestamp(event.occurredAt()),
                event.actor(),
                payload,
                utcTimestamp(clock.instant()));
        registerAfterCommitRelay(eventId);
        return eventId;
    }

    /**
     * Schedules the relay for the row just written in the caller's transaction.
     *
     * <p>A rollback skips materialisation; the scheduled sweeper handles a crash after commit.
     */
    private void registerAfterCommitRelay(String eventId) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            return;
        }
        Long outboxId =
                jdbc.queryForObject(
                        "SELECT id FROM t_audit_outbox WHERE event_id = ?",
                        Long.class,
                        eventId);
        if (outboxId == null) {
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(
                new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        try {
                            relay.relayOne(outboxId);
                        } catch (RuntimeException ex) {
                            log.warn("After-commit audit relay failed for row {}", outboxId, ex);
                        }
                    }
                });
    }

    private Map<String, Object> envelope(String eventId, AuditEvent event) {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("schemaVersion", SCHEMA_VERSION);
        envelope.put("eventId", eventId);
        envelope.put("occurredAt", event.occurredAt().toString());
        envelope.put("aggregateType", event.aggregateType());
        envelope.put("aggregateId", event.aggregateId());
        envelope.put("eventType", event.event());
        envelope.put("fromState", event.fromState());
        envelope.put("toState", event.toState());
        envelope.put("outcome", event.outcome());
        envelope.put("actor", event.actor());
        envelope.put("detail", event.detail());
        return envelope;
    }

    private String serialize(Map<String, Object> envelope) {
        try {
            return objectMapper.writeValueAsString(envelope);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Audit envelope is not serialisable", ex);
        }
    }

    private static Timestamp utcTimestamp(java.time.Instant instant) {
        return Timestamp.valueOf(LocalDateTime.ofInstant(instant, ZoneOffset.UTC));
    }

    private static void requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " must not be blank");
        }
    }
}
