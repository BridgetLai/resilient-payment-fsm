package com.resilientpay.payment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.resilientpay.payment.AbstractIntegrationTest;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Verifies that accepted decisions write a durable pending audit intent. */
class AuditOutboxWriterTest extends AbstractIntegrationTest {

    private static final Instant NOW = Instant.parse("2026-12-05T01:02:03.456Z");

    @Autowired AuditOutboxWriter writer;

    @Autowired JdbcTemplate jdbc;

    @Autowired ObjectMapper json;

    @Autowired PlatformTransactionManager transactionManager;

    @Test
    void recordAcceptedWritesPendingAuditIntent() throws Exception {
        // Given
        AuditEvent event =
                new AuditEvent(
                        "ORDER",
                        "1001",
                        "PAY_SUCCESS",
                        "PAYING",
                        "PAID",
                        "APPLIED",
                        "SYSTEM:webhook",
                        NOW.minusSeconds(1),
                        Map.of("decisionKind", "APPLIED", "channelTxId", "tx-1"));

        // When
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        AtomicReference<Map<String, Object>> rowRef = new AtomicReference<>();
        String eventId =
                transaction.execute(
                        status -> {
                            String id = writer.recordAccepted(event);
                            rowRef.set(
                                    jdbc.queryForMap(
                                            """
                                            SELECT event_id, aggregate_type, aggregate_id,
                                                   event_type, actor, payload, status,
                                                   retry_count
                                              FROM t_audit_outbox
                                             WHERE event_id = ?
                                            """,
                                            id));
                            return id;
                        });

        // Then
        Map<String, Object> row = rowRef.get();
        assertThat(row.get("event_id")).isEqualTo(eventId);
        assertThat(row.get("aggregate_type")).isEqualTo("ORDER");
        assertThat(row.get("aggregate_id")).isEqualTo("1001");
        assertThat(row.get("event_type")).isEqualTo("PAY_SUCCESS");
        assertThat(row.get("actor")).isEqualTo("SYSTEM:webhook");
        assertThat(row.get("status")).isEqualTo("PENDING");
        assertThat(((Number) row.get("retry_count")).intValue()).isZero();

        JsonNode payload = json.readTree(row.get("payload").toString());
        assertThat(payload.get("eventId").asText()).isEqualTo(eventId);
        assertThat(payload.get("aggregateType").asText()).isEqualTo("ORDER");
        assertThat(payload.get("detail").get("decisionKind").asText()).isEqualTo("APPLIED");

        assertThat(occurredAt(eventId))
                .isEqualTo(LocalDateTime.ofInstant(NOW.minusSeconds(1), ZoneOffset.UTC));
        assertThat(nextRetryAt(eventId))
                .isEqualTo(LocalDateTime.ofInstant(NOW, ZoneOffset.UTC));
    }

    @Test
    void acceptedEventRelaysAfterCommit() {
        // Given
        AuditEvent event =
                new AuditEvent(
                        "ORDER",
                        "2002",
                        "PAY_SUCCESS",
                        "PAYING",
                        "PAID",
                        "APPLIED",
                        "SYSTEM:webhook",
                        NOW.minusSeconds(1),
                        Map.of("decisionKind", "APPLIED"));
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);

        // When
        String eventId = transaction.execute(status -> writer.recordAccepted(event));

        // Then
        assertThat(
                        jdbc.queryForObject(
                                "SELECT status FROM t_audit_outbox WHERE event_id = ?",
                                String.class,
                                eventId))
                .isEqualTo("SENT");
        assertThat(
                        jdbc.queryForObject(
                                "SELECT COUNT(*) FROM t_audit_log WHERE event_id = ?",
                                Integer.class,
                                eventId))
                .isEqualTo(1);
    }

    @Test
    void recordAcceptedRollsBackWithTheCallerTransaction() {
        // Given
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        AtomicReference<String> eventId = new AtomicReference<>();
        AuditEvent event =
                new AuditEvent(
                        "ORDER",
                        "1002",
                        "PAY_SUCCESS",
                        "PAYING",
                        "PAID",
                        "APPLIED",
                        "SYSTEM:webhook",
                        NOW,
                        Map.of());

        // When / Then
        assertThatThrownBy(
                        () ->
                                transaction.executeWithoutResult(
                                        status -> {
                                            eventId.set(writer.recordAccepted(event));
                                            throw new IllegalStateException("boom");
                                        }))
                .isInstanceOf(IllegalStateException.class);

        assertThat(outboxCount(eventId.get())).isZero();
    }

    @Test
    void recordAcceptedRejectsAMissingEventName() {
        AuditEvent event =
                new AuditEvent(
                        "ORDER", "1003", null, null, null, "APPLIED", null, NOW, Map.of());

        assertThatThrownBy(() -> writer.recordAccepted(event))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private LocalDateTime occurredAt(String eventId) {
        return jdbc.queryForObject(
                "SELECT occurred_at FROM t_audit_outbox WHERE event_id = ?",
                LocalDateTime.class,
                eventId);
    }

    private LocalDateTime nextRetryAt(String eventId) {
        return jdbc.queryForObject(
                "SELECT next_retry_at FROM t_audit_outbox WHERE event_id = ?",
                LocalDateTime.class,
                eventId);
    }

    private int outboxCount(String eventId) {
        return jdbc.queryForObject(
                "SELECT COUNT(*) FROM t_audit_outbox WHERE event_id = ?",
                Integer.class,
                eventId);
    }

    @TestConfiguration
    static class FixedClockConfiguration {

        @Bean
        @Primary
        Clock fixedClock() {
            return Clock.fixed(NOW, ZoneOffset.UTC);
        }
    }
}
