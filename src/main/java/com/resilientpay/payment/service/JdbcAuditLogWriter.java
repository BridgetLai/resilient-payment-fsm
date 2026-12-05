package com.resilientpay.payment.service;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Inserts audit records into the transactional {@code t_audit_log} table. */
@Component
public class JdbcAuditLogWriter implements AuditLogWriter {

    private final JdbcTemplate jdbc;

    public JdbcAuditLogWriter(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void insert(AuditRecord record) {
        jdbc.update(
                """
                INSERT INTO t_audit_log
                    (event_id, aggregate_type, aggregate_id, `event`, from_state, to_state,
                     outcome, actor, occurred_at, detail, version)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0)
                """,
                record.eventId(),
                record.aggregateType(),
                record.aggregateId(),
                record.event(),
                record.fromState(),
                record.toState(),
                record.outcome(),
                record.actor(),
                Timestamp.valueOf(
                        LocalDateTime.ofInstant(record.occurredAt(), ZoneOffset.UTC)),
                record.detail());
    }
}
