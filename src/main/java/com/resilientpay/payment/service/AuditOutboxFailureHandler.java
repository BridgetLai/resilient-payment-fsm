package com.resilientpay.payment.service;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Persists audit outbox retry and dead-letter outcomes in independent transactions.
 *
 * <p>The relay may call this handler after its materialisation transaction has rolled back. A
 * {@code REQUIRES_NEW} transaction keeps the retry bookkeeping durable even when the business
 * transaction or the failed insert is no longer usable.
 */
@Service
public class AuditOutboxFailureHandler {

    private static final int MAX_ERROR_LENGTH = 1024;

    private final JdbcTemplate jdbc;
    private final AlertSink alerts;

    public AuditOutboxFailureHandler(JdbcTemplate jdbc, AlertSink alerts) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
        this.alerts = Objects.requireNonNull(alerts, "alerts");
    }

    /**
     * Keeps the row pending with an incremented retry count and a future retry time.
     *
     * @param outboxId outbox row identifier
     * @param retryCount new retry count
     * @param nextRetryAt next eligible retry time
     * @param error last failure message
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void scheduleRetry(long outboxId, int retryCount, Instant nextRetryAt, String error) {
        jdbc.update(
                """
                UPDATE t_audit_outbox
                   SET retry_count = ?,
                       next_retry_at = ?,
                       last_error = ?,
                       version = version + 1
                 WHERE id = ?
                   AND status = 'PENDING'
                """,
                retryCount,
                Timestamp.valueOf(LocalDateTime.ofInstant(nextRetryAt, ZoneOffset.UTC)),
                truncate(error),
                outboxId);
    }

    /**
     * Moves the row to the dead-letter state and raises an operations alert.
     *
     * @param outboxId outbox row identifier
     * @param eventId audit event identifier
     * @param error failure reason
     * @param alertCode stable alert code
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void deadLetter(long outboxId, String eventId, String error, String alertCode) {
        String message = truncate(error);
        jdbc.update(
                """
                UPDATE t_audit_outbox
                   SET status = 'DEAD_LETTER',
                       last_error = ?,
                       version = version + 1
                 WHERE id = ?
                   AND status = 'PENDING'
                """,
                message,
                outboxId);

        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("outboxId", outboxId);
        detail.put("eventId", eventId);
        detail.put("error", message);
        alerts.raise(alertCode, detail);
    }

    private static String truncate(String error) {
        if (error == null) {
            return null;
        }
        return error.length() <= MAX_ERROR_LENGTH ? error : error.substring(0, MAX_ERROR_LENGTH);
    }
}
