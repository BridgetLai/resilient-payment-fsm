package com.resilientpay.payment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.resilientpay.payment.AbstractIntegrationTest;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.core.task.TaskExecutor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Red-phase contract for the audit after-commit channel.
 *
 * <p>The accepted path must write the outbox row inside the business transaction and schedule the
 * relay on the outbox executor only after commit. A rollback must schedule nothing. The current
 * writer calls the relay synchronously inside {@code afterCommit}, so the executor assertions fail
 * until the dispatcher is extracted and made asynchronous.
 */
class AuditAfterCommitDispatcherTest extends AbstractIntegrationTest {

    private static final Instant OCCURRED_AT = Instant.parse("2026-12-05T03:00:00Z");

    @Autowired AuditOutboxWriter writer;

    @Autowired RecordingTaskExecutor executor;

    @Autowired JdbcTemplate jdbc;

    @Autowired PlatformTransactionManager transactionManager;

    @BeforeEach
    void clearExecutor() {
        executor.clear();
    }

    @Test
    void acceptedEventIsRelayedOnlyAfterCommitAndOnlyWhenTheScheduledTaskRuns() {
        // Given
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        AtomicReference<String> eventId = new AtomicReference<>();

        // When
        transaction.executeWithoutResult(
                status -> {
                    eventId.set(writer.recordAccepted(event("3001")));
                    assertThat(executor.size()).isZero();
                    assertThat(auditCount(eventId.get())).isZero();
                });

        // Then
        assertThat(executor.size()).isEqualTo(1);
        assertThat(outboxStatus(eventId.get())).isEqualTo("PENDING");
        assertThat(auditCount(eventId.get())).isZero();

        executor.runAll();

        assertThat(outboxStatus(eventId.get())).isEqualTo("SENT");
        assertThat(auditCount(eventId.get())).isEqualTo(1);
    }

    @Test
    void rollbackDoesNotScheduleAnyRelayTask() {
        // Given
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        AtomicReference<String> eventId = new AtomicReference<>();

        // When / Then
        assertThatThrownBy(
                        () ->
                                transaction.executeWithoutResult(
                                        status -> {
                                            eventId.set(writer.recordAccepted(event("3002")));
                                            throw new IllegalStateException("boom");
                                        }))
                .isInstanceOf(IllegalStateException.class);

        assertThat(executor.size()).isZero();
        assertThat(outboxCount(eventId.get())).isZero();
        assertThat(auditCount(eventId.get())).isZero();
    }

    @Test
    void oneTaskIsScheduledForEachAcceptedEventInTheTransaction() {
        // Given
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        AtomicReference<String> first = new AtomicReference<>();
        AtomicReference<String> second = new AtomicReference<>();

        // When
        transaction.executeWithoutResult(
                status -> {
                    first.set(writer.recordAccepted(event("3003")));
                    second.set(writer.recordAccepted(event("3004")));
                });

        // Then
        assertThat(executor.size()).isEqualTo(2);
        assertThat(auditCount(first.get())).isZero();
        assertThat(auditCount(second.get())).isZero();

        executor.runAll();

        assertThat(auditCount(first.get())).isEqualTo(1);
        assertThat(auditCount(second.get())).isEqualTo(1);
    }

    private static AuditEvent event(String aggregateId) {
        return new AuditEvent(
                "ORDER",
                aggregateId,
                "PAY_SUCCESS",
                "PAYING",
                "PAID",
                "APPLIED",
                "SYSTEM:test",
                OCCURRED_AT,
                Map.of("decisionKind", "APPLIED"));
    }

    private String outboxStatus(String eventId) {
        return jdbc.queryForObject(
                "SELECT status FROM t_audit_outbox WHERE event_id = ?", String.class, eventId);
    }

    private int auditCount(String eventId) {
        return jdbc.queryForObject(
                "SELECT COUNT(*) FROM t_audit_log WHERE event_id = ?", Integer.class, eventId);
    }

    private int outboxCount(String eventId) {
        return jdbc.queryForObject(
                "SELECT COUNT(*) FROM t_audit_outbox WHERE event_id = ?",
                Integer.class,
                eventId);
    }

    /** Captures scheduled relay tasks without running them. */
    static final class RecordingTaskExecutor implements TaskExecutor {

        private final List<Runnable> tasks = new CopyOnWriteArrayList<>();

        @Override
        public void execute(Runnable task) {
            tasks.add(task);
        }

        int size() {
            return tasks.size();
        }

        void runAll() {
            List<Runnable> pending = List.copyOf(tasks);
            tasks.clear();
            pending.forEach(Runnable::run);
        }

        void clear() {
            tasks.clear();
        }
    }

    @TestConfiguration
    static class RecordingExecutorConfiguration {

        @Bean
        @Primary
        RecordingTaskExecutor recordingTaskExecutor() {
            return new RecordingTaskExecutor();
        }

        @Bean
        @Primary
        AuditAfterCommitDispatcher auditAfterCommitDispatcher(
                AuditOutboxRelay relay, RecordingTaskExecutor executor) {
            return new AuditAfterCommitDispatcher(relay, executor, true);
        }
    }
}
