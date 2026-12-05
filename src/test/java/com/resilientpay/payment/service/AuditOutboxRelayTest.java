package com.resilientpay.payment.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.resilientpay.payment.AbstractIntegrationTest;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Red-phase contract for the audit outbox relay.
 *
 * <p>{@link AuditOutboxRelay} and {@link AuditRelayOutcome} do not exist yet. These tests define
 * when the relay emits one audit row, when delivery is idempotent, and which failures become
 * dead letters. Rows are seeded through JDBC so the tests exercise the relay rather than an
 * outbox entity that has not been written yet.
 */
class AuditOutboxRelayTest extends AbstractIntegrationTest {

    private static final Instant OCCURRED_AT = Instant.parse("2026-12-04T10:15:30.123Z");
    private static final Instant CLOCK_INSTANT = Instant.parse("2026-12-05T00:00:00Z");
    private static final String EVENT_TYPE = "PAY_SUCCESS";
    private static final String ALERT_PAYLOAD_INVALID = "AUDIT_PAYLOAD_INVALID";
    private static final String ALERT_EVENT_ID_MISMATCH = "AUDIT_EVENT_ID_MISMATCH";
    private static final String ALERT_DEAD_LETTER = "AUDIT_OUTBOX_DEAD_LETTER";

    @Autowired AuditOutboxRelay relay;

    @Autowired FlakyAuditLogWriter auditWriter;

    @Autowired JdbcTemplate jdbc;

    @Autowired TestAlertSink alerts;

    @BeforeEach
    void clearAlerts() {
        alerts.clear();
    }

    @Test
    void relayMaterialisesAuditRowAndMarksOutboxSent() {
        // Given
        long outboxId =
                insertPending(
                        "evt-1",
                        "ORDER",
                        "1001",
                        "SYSTEM:webhook",
                        payload("evt-1", "ORDER", "1001"));

        // When
        AuditRelayOutcome outcome = relay.relayOne(outboxId);

        // Then
        assertThat(outcome).isEqualTo(AuditRelayOutcome.SENT);
        assertThat(outboxStatus(outboxId)).isEqualTo("SENT");
        assertThat(outboxRetryCount(outboxId)).isZero();
        assertThat(outboxLastError(outboxId)).isNull();
        assertThat(auditCount("evt-1")).isEqualTo(1);

        Map<String, Object> row =
                jdbc.queryForMap(
                        """
                        SELECT event_id, aggregate_type, aggregate_id, `event`,
                               from_state, to_state, outcome, actor, detail
                          FROM t_audit_log
                         WHERE event_id = ?
                        """,
                        "evt-1");
        assertThat(row.get("event_id")).isEqualTo("evt-1");
        assertThat(row.get("aggregate_type")).isEqualTo("ORDER");
        assertThat(row.get("aggregate_id")).isEqualTo("1001");
        assertThat(row.get("event")).isEqualTo("PAY_SUCCESS");
        assertThat(row.get("from_state")).isEqualTo("PAYING");
        assertThat(row.get("to_state")).isEqualTo("PAID");
        assertThat(row.get("outcome")).isEqualTo("APPLIED");
        assertThat(row.get("actor")).isEqualTo("SYSTEM:webhook");
        assertThat(row.get("detail").toString()).contains("\"decisionKind\"");
        assertThat(storedOccurredAt("evt-1"))
                .isEqualTo(LocalDateTime.ofInstant(OCCURRED_AT, ZoneOffset.UTC));
    }

    @Test
    void secondRelayOfAnAlreadySentRowIsIdempotent() {
        // Given
        long outboxId =
                insertPending(
                        "evt-2",
                        "ORDER",
                        "1001",
                        "SYSTEM:webhook",
                        payload("evt-2", "ORDER", "1001"));
        assertThat(relay.relayOne(outboxId)).isEqualTo(AuditRelayOutcome.SENT);

        // When
        AuditRelayOutcome second = relay.relayOne(outboxId);

        // Then
        assertThat(second).isEqualTo(AuditRelayOutcome.ALREADY_SENT);
        assertThat(auditCount("evt-2")).isEqualTo(1);
        assertThat(outboxStatus(outboxId)).isEqualTo("SENT");
    }

    @Test
    void anAuditRowWithTheSameEventIdIsNotInsertedTwice() {
        // Given
        long outboxId =
                insertPending(
                        "evt-3",
                        "ORDER",
                        "1001",
                        "SYSTEM:webhook",
                        payload("evt-3", "ORDER", "1001"));
        jdbc.update(
                """
                INSERT INTO t_audit_log
                    (event_id, aggregate_type, aggregate_id, `event`, outcome, version)
                VALUES (?, 'ORDER', '1001', 'PAY_SUCCESS', 'APPLIED', 0)
                """,
                "evt-3");

        // When
        AuditRelayOutcome outcome = relay.relayOne(outboxId);

        // Then
        assertThat(outcome).isEqualTo(AuditRelayOutcome.ALREADY_SENT);
        assertThat(auditCount("evt-3")).isEqualTo(1);
        assertThat(outboxStatus(outboxId)).isEqualTo("SENT");
    }

    @Test
    void anAlreadySentOutboxRowIsNotReprocessed() {
        // Given
        long outboxId =
                insertOutbox(
                        "evt-4",
                        "ORDER",
                        "1001",
                        "SYSTEM:webhook",
                        payload("evt-4", "ORDER", "1001"),
                        "SENT");

        // When
        AuditRelayOutcome outcome = relay.relayOne(outboxId);

        // Then
        assertThat(outcome).isEqualTo(AuditRelayOutcome.ALREADY_SENT);
        assertThat(auditCount("evt-4")).isZero();
    }

    @Test
    void anUnknownOutboxIdReturnsNotFound() {
        assertThat(relay.relayOne(999_999L)).isEqualTo(AuditRelayOutcome.NOT_FOUND);
    }

    @Test
    void aPayloadWithoutEventIdGoesToDeadLetter() {
        // Given
        String invalidPayload =
                """
                {
                  "schemaVersion": 1,
                  "occurredAt": "2026-12-04T10:15:30.123Z",
                  "aggregateType": "ORDER",
                  "aggregateId": "1001",
                  "eventType": "PAY_SUCCESS",
                  "outcome": "APPLIED"
                }
                """;
        long outboxId =
                insertPending("evt-5", "ORDER", "1001", "SYSTEM:webhook", invalidPayload);

        // When
        AuditRelayOutcome outcome = relay.relayOne(outboxId);

        // Then
        assertThat(outcome).isEqualTo(AuditRelayOutcome.DEAD_LETTER);
        assertThat(outboxStatus(outboxId)).isEqualTo("DEAD_LETTER");
        assertThat(outboxLastError(outboxId)).isNotBlank();
        assertThat(auditCount("evt-5")).isZero();
        assertThat(alerts.contains(ALERT_PAYLOAD_INVALID)).isTrue();
    }

    @Test
    void aPayloadEventIdThatDoesNotMatchTheOutboxRowGoesToDeadLetter() {
        // Given
        long outboxId =
                insertPending(
                        "evt-6",
                        "ORDER",
                        "1001",
                        "SYSTEM:webhook",
                        payload("different-event", "ORDER", "1001"));

        // When
        AuditRelayOutcome outcome = relay.relayOne(outboxId);

        // Then
        assertThat(outcome).isEqualTo(AuditRelayOutcome.DEAD_LETTER);
        assertThat(outboxStatus(outboxId)).isEqualTo("DEAD_LETTER");
        assertThat(auditCount("evt-6")).isZero();
        assertThat(alerts.contains(ALERT_EVENT_ID_MISMATCH)).isTrue();
    }

    @Test
    void aRefundPayloadKeepsTheRefundAggregate() {
        // Given
        long outboxId =
                insertPending(
                        "evt-7",
                        "REFUND",
                        "RF-ORD-1",
                        "SYSTEM:webhook",
                        payload("evt-7", "REFUND", "RF-ORD-1"));

        // When
        AuditRelayOutcome outcome = relay.relayOne(outboxId);

        // Then
        assertThat(outcome).isEqualTo(AuditRelayOutcome.SENT);
        Map<String, Object> row =
                jdbc.queryForMap(
                        "SELECT aggregate_type, aggregate_id FROM t_audit_log WHERE event_id = ?",
                        "evt-7");
        assertThat(row.get("aggregate_type")).isEqualTo("REFUND");
        assertThat(row.get("aggregate_id")).isEqualTo("RF-ORD-1");
    }

    @Test
    void optionalPayloadFieldsMayBeAbsent() {
        // Given
        String minimalPayload =
                """
                {
                  "schemaVersion": 1,
                  "eventId": "evt-8",
                  "occurredAt": "2026-12-04T10:15:30.123Z",
                  "aggregateType": "ORDER",
                  "aggregateId": "1001",
                  "eventType": "PAY_SUCCESS",
                  "outcome": "APPLIED"
                }
                """;
        long outboxId = insertPending("evt-8", "ORDER", "1001", null, minimalPayload);

        // When
        AuditRelayOutcome outcome = relay.relayOne(outboxId);

        // Then
        assertThat(outcome).isEqualTo(AuditRelayOutcome.SENT);
        Map<String, Object> row =
                jdbc.queryForMap(
                        """
                        SELECT actor, from_state, to_state
                          FROM t_audit_log
                         WHERE event_id = ?
                        """,
                        "evt-8");
        assertThat(row.get("actor")).isNull();
        assertThat(row.get("from_state")).isNull();
        assertThat(row.get("to_state")).isNull();
    }

    @Test
    void transientFailureSchedulesRetryAndKeepsTheRowPending() {
        // Given
        long outboxId = insertPendingWithRetryCount("evt-r1", 0);
        auditWriter.failNext(new DataAccessResourceFailureException("db down"));

        // When
        AuditRelayOutcome outcome = relay.relayOne(outboxId);

        // Then
        assertThat(outcome).isEqualTo(AuditRelayOutcome.RETRY_SCHEDULED);
        assertThat(outboxStatus(outboxId)).isEqualTo("PENDING");
        assertThat(outboxRetryCount(outboxId)).isEqualTo(1);
        assertThat(outboxLastError(outboxId)).contains("db down");
        assertThat(nextRetryAt(outboxId))
                .isEqualTo(
                        LocalDateTime.ofInstant(
                                CLOCK_INSTANT.plusSeconds(10), ZoneOffset.UTC));
        assertThat(auditCount("evt-r1")).isZero();
    }

    @Test
    void retryBackoffGrowsWithTheRetryCount() {
        // Given
        long outboxId = insertPendingWithRetryCount("evt-r3", 2);
        auditWriter.failNext(new DataAccessResourceFailureException("db down"));

        // When
        AuditRelayOutcome outcome = relay.relayOne(outboxId);

        // Then
        assertThat(outcome).isEqualTo(AuditRelayOutcome.RETRY_SCHEDULED);
        assertThat(outboxRetryCount(outboxId)).isEqualTo(3);
        assertThat(nextRetryAt(outboxId))
                .isEqualTo(
                        LocalDateTime.ofInstant(
                                CLOCK_INSTANT.plusSeconds(40), ZoneOffset.UTC));
    }

    @Test
    void exhaustedRetriesMoveTheRowToDeadLetter() {
        // Given
        long outboxId = insertPendingWithRetryCount("evt-r6", 6);
        auditWriter.failNext(new DataAccessResourceFailureException("db down"));

        // When
        AuditRelayOutcome outcome = relay.relayOne(outboxId);

        // Then
        assertThat(outcome).isEqualTo(AuditRelayOutcome.DEAD_LETTER);
        assertThat(outboxStatus(outboxId)).isEqualTo("DEAD_LETTER");
        assertThat(outboxLastError(outboxId)).isNotBlank();
        assertThat(auditCount("evt-r6")).isZero();
        assertThat(alerts.contains(ALERT_DEAD_LETTER)).isTrue();
    }

    private long insertPending(
            String eventId,
            String aggregateType,
            String aggregateId,
            String actor,
            String payload) {
        return insertOutbox(eventId, aggregateType, aggregateId, actor, payload, "PENDING", 0);
    }

    private long insertPendingWithRetryCount(String eventId, int retryCount) {
        return insertOutbox(
                eventId,
                "ORDER",
                "1001",
                "SYSTEM:webhook",
                payload(eventId, "ORDER", "1001"),
                "PENDING",
                retryCount);
    }

    private long insertOutbox(
            String eventId,
            String aggregateType,
            String aggregateId,
            String actor,
            String payload,
            String status) {
        return insertOutbox(eventId, aggregateType, aggregateId, actor, payload, status, 0);
    }

    private long insertOutbox(
            String eventId,
            String aggregateType,
            String aggregateId,
            String actor,
            String payload,
            String status,
            int retryCount) {
        jdbc.update(
                """
                INSERT INTO t_audit_outbox
                    (event_id, aggregate_type, aggregate_id, event_type, occurred_at, actor,
                     payload, status, retry_count, next_retry_at, version)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0)
                """,
                eventId,
                aggregateType,
                aggregateId,
                EVENT_TYPE,
                Timestamp.from(OCCURRED_AT),
                actor,
                payload,
                status,
                retryCount,
                Timestamp.from(Instant.now()));
        return jdbc.queryForObject(
                "SELECT id FROM t_audit_outbox WHERE event_id = ?", Long.class, eventId);
    }

    private String outboxStatus(long id) {
        return jdbc.queryForObject(
                "SELECT status FROM t_audit_outbox WHERE id = ?", String.class, id);
    }

    private int outboxRetryCount(long id) {
        return jdbc.queryForObject(
                "SELECT retry_count FROM t_audit_outbox WHERE id = ?", Integer.class, id);
    }

    private String outboxLastError(long id) {
        return jdbc.queryForObject(
                "SELECT last_error FROM t_audit_outbox WHERE id = ?", String.class, id);
    }

    private LocalDateTime nextRetryAt(long id) {
        return jdbc.queryForObject(
                "SELECT next_retry_at FROM t_audit_outbox WHERE id = ?",
                LocalDateTime.class,
                id);
    }

    private int auditCount(String eventId) {
        return jdbc.queryForObject(
                "SELECT COUNT(*) FROM t_audit_log WHERE event_id = ?", Integer.class, eventId);
    }

    private LocalDateTime storedOccurredAt(String eventId) {
        return jdbc.queryForObject(
                "SELECT occurred_at FROM t_audit_log WHERE event_id = ?",
                LocalDateTime.class,
                eventId);
    }

    private static String payload(String eventId, String aggregateType, String aggregateId) {
        return """
                {
                  "schemaVersion": 1,
                  "eventId": "%s",
                  "occurredAt": "2026-12-04T10:15:30.123Z",
                  "aggregateType": "%s",
                  "aggregateId": "%s",
                  "eventType": "PAY_SUCCESS",
                  "fromState": "PAYING",
                  "toState": "PAID",
                  "outcome": "APPLIED",
                  "actor": {"type": "SYSTEM", "id": "webhook", "storeId": "S-001"},
                  "detail": {"decisionKind": "APPLIED"}
                }
                """
                .formatted(eventId, aggregateType, aggregateId);
    }

    @TestConfiguration
    static class AuditRelayTestConfiguration {

        @Bean
        @Primary
        TestAlertSink testAlertSink() {
            return new TestAlertSink();
        }

        @Bean
        @Primary
        FlakyAuditLogWriter flakyAuditLogWriter(JdbcAuditLogWriter delegate) {
            return new FlakyAuditLogWriter(delegate);
        }

        @Bean
        @Primary
        Clock fixedClock() {
            return Clock.fixed(CLOCK_INSTANT, ZoneOffset.UTC);
        }
    }

    /** Delegates to the production writer unless the test armed one transient failure. */
    static final class FlakyAuditLogWriter implements AuditLogWriter {

        private final AuditLogWriter delegate;
        private final AtomicReference<RuntimeException> nextFailure = new AtomicReference<>();

        FlakyAuditLogWriter(AuditLogWriter delegate) {
            this.delegate = delegate;
        }

        void failNext(RuntimeException failure) {
            nextFailure.set(failure);
        }

        @Override
        public void insert(AuditRecord record) {
            RuntimeException failure = nextFailure.getAndSet(null);
            if (failure != null) {
                throw failure;
            }
            delegate.insert(record);
        }
    }
}
