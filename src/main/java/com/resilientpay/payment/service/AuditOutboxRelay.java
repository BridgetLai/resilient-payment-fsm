package com.resilientpay.payment.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Materialises one pending audit outbox row into {@code t_audit_log}.
 *
 * <p>The relay is idempotent on {@code event_id}: a duplicate delivery or a pre-existing audit row
 * marks the outbox row sent without inserting a second audit row. A malformed payload, a payload
 * that does not match its outbox row, or an invalid aggregate is a dead letter with a P1 alert; it
 * must not be retried forever.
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

    private static final String STATUS_PENDING = "PENDING";
    private static final String STATUS_SENT = "SENT";

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final AlertSink alerts;

    public AuditOutboxRelay(
            JdbcTemplate jdbc, ObjectMapper objectMapper, AlertSink alerts) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
        this.alerts = Objects.requireNonNull(alerts, "alerts");
    }

    /**
     * Materialises one audit outbox row.
     *
     * @param outboxId audit outbox row identifier
     * @return outcome of this attempt
     */
    @Transactional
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
            return deadLetter(row, invalid.getMessage(), invalid.alertCode());
        }

        if (auditExists(payload.eventId())) {
            markSent(row.id());
            return AuditRelayOutcome.ALREADY_SENT;
        }

        try {
            insertAudit(row, payload);
        } catch (DuplicateKeyException duplicate) {
            // A concurrent relay won the event_id unique key; the audit row is already there.
            markSent(row.id());
            return AuditRelayOutcome.ALREADY_SENT;
        }

        markSent(row.id());
        return AuditRelayOutcome.SENT;
    }

    private OutboxRow find(long outboxId) {
        List<OutboxRow> rows =
                jdbc.query(
                        """
                        SELECT id, event_id, aggregate_type, aggregate_id, event_type, actor,
                               payload, status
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
                                        rs.getString("status")),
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

        return new Payload(
                eventId,
                row.aggregateType(),
                row.aggregateId(),
                eventType,
                text(root, "fromState"),
                text(root, "toState"),
                outcome,
                occurredAt,
                row.payload());
    }

    private boolean auditExists(String eventId) {
        Integer count =
                jdbc.queryForObject(
                        "SELECT COUNT(*) FROM t_audit_log WHERE event_id = ?",
                        Integer.class,
                        eventId);
        return count != null && count > 0;
    }

    private void insertAudit(OutboxRow row, Payload payload) {
        jdbc.update(
                """
                INSERT INTO t_audit_log
                    (event_id, aggregate_type, aggregate_id, `event`, from_state, to_state,
                     outcome, actor, occurred_at, detail, version)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0)
                """,
                payload.eventId(),
                payload.aggregateType(),
                payload.aggregateId(),
                payload.eventType(),
                payload.fromState(),
                payload.toState(),
                payload.outcome(),
                row.actor(),
                Timestamp.valueOf(
                        LocalDateTime.ofInstant(payload.occurredAt(), ZoneOffset.UTC)),
                payload.rawJson());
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

    private AuditRelayOutcome deadLetter(OutboxRow row, String error, String alertCode) {
        jdbc.update(
                """
                UPDATE t_audit_outbox
                   SET status = 'DEAD_LETTER',
                       last_error = ?,
                       version = version + 1
                 WHERE id = ?
                   AND status = 'PENDING'
                """,
                error,
                row.id());

        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("outboxId", row.id());
        detail.put("eventId", row.eventId());
        detail.put("error", error);
        alerts.raise(alertCode, detail);
        return AuditRelayOutcome.DEAD_LETTER;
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
            String status) {}

    private record Payload(
            String eventId,
            String aggregateType,
            String aggregateId,
            String eventType,
            String fromState,
            String toState,
            String outcome,
            Instant occurredAt,
            String rawJson) {}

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
