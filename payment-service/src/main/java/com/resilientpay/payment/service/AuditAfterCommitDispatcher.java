package com.resilientpay.payment.service;

import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.task.TaskExecutor;
import org.springframework.stereotype.Component;

/**
 * Dispatches the first audit relay attempt after the business transaction commits.
 *
 * <p>Production runs the attempt on the outbox executor so the request thread can release its
 * order lock first. Tests disable async so they can assert the materialised outcome immediately.
 * A rejected task or a relay failure leaves the row pending for the scheduled sweeper.
 */
@Component
public class AuditAfterCommitDispatcher {

    private static final Logger log = LoggerFactory.getLogger(AuditAfterCommitDispatcher.class);

    private final AuditOutboxRelay relay;
    private final TaskExecutor executor;
    private final boolean asyncEnabled;

    public AuditAfterCommitDispatcher(
            AuditOutboxRelay relay,
            @Qualifier("outboxDispatcherExecutor") TaskExecutor executor,
            @Value("${outbox.after-commit.async-enabled:true}") boolean asyncEnabled) {
        this.relay = Objects.requireNonNull(relay, "relay");
        this.executor = Objects.requireNonNull(executor, "executor");
        this.asyncEnabled = asyncEnabled;
    }

    /**
     * Schedules the first relay attempt after commit.
     *
     * @param outboxId audit outbox row identifier
     */
    public void dispatchAfterCommitAsync(long outboxId) {
        if (!asyncEnabled) {
            dispatchAfterCommit(outboxId);
            return;
        }
        try {
            executor.execute(() -> dispatchAfterCommit(outboxId));
        } catch (RuntimeException ex) {
            // The sweeper owns the retry budget when the executor cannot accept the task.
            log.warn("Could not schedule audit relay for row {}", outboxId, ex);
        }
    }

    /**
     * Runs one relay attempt, absorbing failures so the committed business transaction is never
     * affected.
     *
     * @param outboxId audit outbox row identifier
     */
    public void dispatchAfterCommit(long outboxId) {
        try {
            relay.relayOne(outboxId);
        } catch (RuntimeException ex) {
            log.warn("After-commit audit relay failed for row {}", outboxId, ex);
        }
    }
}
