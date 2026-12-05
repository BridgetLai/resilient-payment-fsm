package com.resilientpay.payment.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Objects;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Materialises one pending audit outbox row into {@code t_audit_log}.
 *
 * <p>The relay is idempotent on {@code event_id}: a duplicate delivery or a pre-existing audit row
 * marks the outbox row sent without inserting a second audit row. A malformed payload, a payload
 * that does not match its outbox row, or an invalid aggregate is a dead letter with a P1 alert; it
 * must not be retried forever. A transient write failure increments the retry count and schedules
 * an exponential backoff; exhaustion is a dead letter.
 *
 * <p>The payload is the self-contained audit envelope documented in
 * {@code docs/superpowers/specs/2026-12-04-audit-log-design.md}. The outbox row's aggregate and
 * actor are authoritative; the payload supplies the event, states, outcome, business time, and the
 * detail JSON.
 */
@Service
public class AuditOutboxRelay {

    static final String ALERT_PAYLOAD_INVALID = "AUDIT_PAYLOAD_INVALID";
    static final String ALERT_EVENT_ID_MISMATCH = "AUDIT_EVENT_ID_MISMATCH";
    static final String ALERT_DEAD_LETTER = "AUDIT_OUTBOX_DEAD_LETTER";

    private static final String STATUS_PENDING = "PENDING";
    private static final String STATUS_SENT = "SENT";
    private static final int MAX_RETRY_COUNT = 6;
    private static final Duration BASE_BACKOFF = Duration.ofSeconds(10);
    private static final Duration MAX_BACKOFF = Duration.ofMinutes(10);

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final AuditLogWriter auditLogWriter;
    private final AuditOutboxFailureHandler failureHandler;
    private final Clock clock;
    private final TransactionTemplate transactions;

    public AuditOutboxRelay(
            JdbcTemplate jdbc,
            ObjectMapper objectMapper,
            AuditLogWriter auditLogWriter,
            AuditOutboxFailureHandler failureHandler,
            Clock clock,
            PlatformTransactionManager transactionManager) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
        this.auditLogWriter = Objects.requireNonNull(auditLogWriter, "auditLogWriter");
        this.failureHandler = Objects.requireNonNull(failureHandler, "failureHandler");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.transactions =
                new TransactionTemplate(
                        Objects.requireNonNull(transactionManager, "transactionManager"));
        // The relay also runs from an after-commit callback, where the business transaction has
        // committed but its resources are still bound to the thread.
        this.transactions.setPropagationBehavior(
                TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /**
     * Materialises one audit outbox row.
     *
     * @param outboxId audit outbox row identifier
     * @return outcome of this attempt
     */
    public AuditRelayOutcome relayOne(long outboxId) {
        OutboxRow row = find(outboxId);
        if (row == null) {
            return AuditRelayOutcome.NOT_FOUND;
        }
        if (STATUS_SENT.equals(row.status())) {
            return AuditRelayOutcome.ALREADY_SENT;
        }
        if (!STATUS_PENDING.equals(row.status())) {
            return AuditRelayOutcome.DEAD_LETTER;
        }

        Payload payload;
        try {
            payload = parse(row);
        } catch (InvalidAuditPayloadException invalid) {
            failureHandler.deadLetter(
                    row.id(), row.eventId(), invalid.getMessage(), invalid.alertCode());
            return AuditRelayOutcome.DEAD_LETTER;
        }

        if (auditExists(payload.eventId())) {
            markSent(outboxId);
            return AuditRelayOutcome.ALREADY_SENT;
        }

        try {
            AuditRelayOutcome outcome =
                    transactions.execute(
                            status -> {
                                try {
                                    auditLogWriter.insert(toRecord(row, payload));
                                    markSent(outboxId);
                                    return AuditRelayOutcome.SENT;
                                } catch (DuplicateKeyException duplicate) {
                                    // A concurrent relay won the event_id unique key; the audit
                                    // row is already there.
                                    markSent(outboxId);
                                    return AuditRelayOutcome.ALREADY_SENT;
                                }
                            });
            return Objects.requireNonNull(outcome, "transaction result");
        } catch (DataAccessException failure) {
            return scheduleRetryOrDeadLetter(row, failure);
        }
    }

    private OutboxRow find(long outboxId) {
        List<OutboxRow> rows =
                jdbc.query(
                        """
                        SELECT id, event_id, aggregate_type, aggregate_id, event_type, actor,
                               payload, status, retry_count
                          FROM t_audit_outbox
                         WHERE id = ?
                        """,
                        (rs, rowNum) ->
                                new OutboxRow(
                                        rs.getLong("id"),
                                        rs.getString("event_id"),
                                        rs.getString("aggregate_type"),
                                        rs.getString("aggregate_id"),
                                        rs.getString("event_type"),
                                        rs.getString("actor"),
                                        rs.getString("payload"),
                                        rs.getString("status"),
                                        rs.getInt("retry_count")),
                        outboxId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private Payload parse(OutboxRow row) {
        JsonNode root;
        try {
            root = objectMapper.readTree(row.payload());
        } catch (JsonProcessingException ex) {
            throw new InvalidAuditPayloadException(
                    "Audit payload is not valid JSON", ALERT_PAYLOAD_INVALID);
        }

        String eventId = text(root, "eventId");
        String aggregateType = text(root, "aggregateType");
        String aggregateId = text(root, "aggregateId");
        String eventType = text(root, "eventType");
        String outcome = text(root, "outcome");
        String occurredAtText = text(root, "occurredAt");
        if (isBlank(eventId)
                || isBlank(aggregateType)
                || isBlank(aggregateId)
                || isBlank(eventType)
                || isBlank(outcome)
                || isBlank(occurredAtText)) {
            throw new InvalidAuditPayloadException(
                    "Audit payload is missing required fields", ALERT_PAYLOAD_INVALID);
        }

        Instant occurredAt;
        try {
            occurredAt = Instant.parse(occurredAtText);
        } catch (DateTimeParseException ex) {
            throw new InvalidAuditPayloadException(
                    "Audit payload occurredAt is not an ISO-8601 instant",
                    ALERT_PAYLOAD_INVALID);
        }

        if (!row.eventId().equals(eventId)) {
            throw new InvalidAuditPayloadException(
                    "Audit payload eventId does not match the outbox row",
                    ALERT_EVENT_ID_MISMATCH);
        }
        if (!row.aggregateType().equals(aggregateType)
                || !row.aggregateId().equals(aggregateId)) {
            throw new InvalidAuditPayloadException(
                    "Audit payload aggregate does not match the outbox row",
                    ALERT_PAYLOAD_INVALID);
        }
        if (!row.eventType().equals(eventType)) {
            throw new InvalidAuditPayloadException(
                    "Audit payload eventType does not match the outbox row",
                    ALERT_PAYLOAD_INVALID);
        }

        JsonNode detailNode = root.get("detail");
        String detailJson =
                detailNode == null || detailNode.isNull() ? null : detailNode.toString();
        return new Payload(
                eventId,
                row.aggregateType(),
                row.aggregateId(),
                eventType,
                text(root, "fromState"),
                text(root, "toState"),
                outcome,
                occurredAt,
                detailJson);
    }

    private boolean auditExists(String eventId) {
        Integer count =
                jdbc.queryForObject(
                        "SELECT COUNT(*) FROM t_audit_log WHERE event_id = ?",
                        Integer.class,
                        eventId);
        return count != null && count > 0;
    }

    private void markSent(long outboxId) {
        jdbc.update(
                """
                UPDATE t_audit_outbox
                   SET status = 'SENT',
                       last_error = NULL,
                       version = version + 1
                 WHERE id = ?
                   AND status = 'PENDING'
                """,
                outboxId);
    }

    private AuditRelayOutcome scheduleRetryOrDeadLetter(
            OutboxRow row, DataAccessException failure) {
        String error = errorMessage(failure);
        int nextRetry = row.retryCount() + 1;
        if (nextRetry > MAX_RETRY_COUNT) {
            failureHandler.deadLetter(row.id(), row.eventId(), error, ALERT_DEAD_LETTER);
            return AuditRelayOutcome.DEAD_LETTER;
        }
        Instant nextRetryAt = clock.instant().plus(backoff(nextRetry));
        failureHandler.scheduleRetry(row.id(), nextRetry, nextRetryAt, error);
        return AuditRelayOutcome.RETRY_SCHEDULED;
    }

    private static Duration backoff(int retryCount) {
        long multiplier = 1L << Math.min(retryCount - 1, 20);
        long seconds =
                Math.min(BASE_BACKOFF.getSeconds() * multiplier, MAX_BACKOFF.getSeconds());
        return Duration.ofSeconds(seconds);
    }

    private static String errorMessage(DataAccessException failure) {
        String message = failure.getMessage();
        if (message == null || message.isBlank()) {
            return failure.getClass().getSimpleName();
        }
        return message;
    }

    private static AuditRecord toRecord(OutboxRow row, Payload payload) {
        return new AuditRecord(
                payload.eventId(),
                payload.aggregateType(),
                payload.aggregateId(),
                payload.eventType(),
                payload.fromState(),
                payload.toState(),
                payload.outcome(),
                row.actor(),
                payload.occurredAt(),
                payload.detailJson());
    }

    private static String text(JsonNode root, String field) {
        JsonNode node = root.get(field);
        return node == null || node.isNull() ? null : node.asText();
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private record OutboxRow(
            long id,
            String eventId,
            String aggregateType,
            String aggregateId,
            String eventType,
            String actor,
            String payload,
            String status,
            int retryCount) {}

    private record Payload(
            String eventId,
            String aggregateType,
            String aggregateId,
            String eventType,
            String fromState,
            String toState,
            String outcome,
            Instant occurredAt,
            String detailJson) {}

    private static final class InvalidAuditPayloadException extends RuntimeException {

        private final String alertCode;

        private InvalidAuditPayloadException(String message, String alertCode) {
            super(message);
            this.alertCode = alertCode;
        }

        private String alertCode() {
            return alertCode;
        }
    }
}
