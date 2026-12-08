package com.resilientpay.payment.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.resilientpay.payment.AbstractIntegrationTest;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

/** Verifies that the scheduled audit relay sweeps due pending rows. */
@TestPropertySource(properties = "audit.outbox.sweep-enabled=true")
class AuditOutboxSweeperTest extends AbstractIntegrationTest {

    private static final Instant NOW = Instant.parse("2026-12-05T02:00:00Z");

    @Autowired AuditOutboxSweeper sweeper;

    @Autowired JdbcTemplate jdbc;

    @Autowired Clock clock;

    @Test
    void sweepRelaysDuePendingRows() {
        // Given
        String eventId = "sweep-" + Instant.now().toEpochMilli();
        String payload =
                """
                {"schemaVersion":1,"eventId":"%s","occurredAt":"2026-12-05T01:00:00Z",
                 "aggregateType":"ORDER","aggregateId":"1001","eventType":"PAY_SUCCESS",
                 "fromState":"PAYING","toState":"PAID","outcome":"APPLIED",
                 "actor":"SYSTEM:test","detail":{}}
                """
                        .formatted(eventId);
        jdbc.update(
                """
                INSERT INTO t_audit_outbox
                    (event_id, aggregate_type, aggregate_id, event_type, occurred_at, actor,
                     payload, status, retry_count, next_retry_at, version)
                VALUES (?, 'ORDER', '1001', 'PAY_SUCCESS', ?, 'SYSTEM:test', ?,
                        'PENDING', 0, ?, 0)
                """,
                eventId,
                Timestamp.from(NOW.minusSeconds(1)),
                payload,
                Timestamp.from(clock.instant().minusSeconds(1)));

        // When
        sweeper.sweep();

        // Then
        assertThat(status(eventId)).isEqualTo("SENT");
        assertThat(
                        jdbc.queryForObject(
                                "SELECT COUNT(*) FROM t_audit_log WHERE event_id = ?",
                                Integer.class,
                                eventId))
                .isEqualTo(1);
    }

    private String status(String eventId) {
        return jdbc.queryForObject(
                "SELECT status FROM t_audit_outbox WHERE event_id = ?", String.class, eventId);
    }
}
