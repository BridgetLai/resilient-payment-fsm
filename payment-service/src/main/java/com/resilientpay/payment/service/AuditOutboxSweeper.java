package com.resilientpay.payment.service;

import java.sql.Timestamp;
import java.time.Clock;
import java.util.List;
import java.util.Objects;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Sweeps due pending audit outbox rows into {@code t_audit_log}.
 *
 * <p>The after-commit path materialises an accepted decision immediately. This sweep is the
 * fallback for a process crash, a relay failure, or a row written outside a transaction. The
 * interval is configurable and can be disabled in tests.
 */
@Component
public class AuditOutboxSweeper {

    private static final int BATCH_SIZE = 100;

    private final JdbcTemplate jdbc;
    private final AuditOutboxRelay relay;
    private final Clock clock;
    private final boolean enabled;

    public AuditOutboxSweeper(
            JdbcTemplate jdbc,
            AuditOutboxRelay relay,
            Clock clock,
            @Value("${audit.outbox.sweep-enabled:true}") boolean enabled) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
        this.relay = Objects.requireNonNull(relay, "relay");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.enabled = enabled;
    }

    /** Scheduled entry point; a disabled sweeper is a no-op. */
    @Scheduled(fixedDelayString = "${audit.outbox.sweep-interval-ms:2000}")
    public void scheduledSweep() {
        if (enabled) {
            sweep();
        }
    }

    /** Relays every due pending audit outbox row. */
    public void sweep() {
        List<Long> ids =
                jdbc.queryForList(
                        """
                        SELECT id
                          FROM t_audit_outbox
                         WHERE status = 'PENDING'
                           AND next_retry_at <= ?
                         ORDER BY id
                         LIMIT ?
                        """,
                        Long.class,
                        Timestamp.from(clock.instant()),
                        BATCH_SIZE);
        for (Long id : ids) {
            relay.relayOne(id);
        }
    }
}
