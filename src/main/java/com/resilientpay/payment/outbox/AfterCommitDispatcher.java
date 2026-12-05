package com.resilientpay.payment.outbox;

import com.resilientpay.payment.persistence.entity.OutboxEventEntity;
import com.resilientpay.payment.persistence.repository.OutboxEventRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.task.TaskExecutor;
import org.springframework.stereotype.Component;

/**
 * Attempts the first delivery of a newly committed outbox row.
 *
 * <p>Only success is recorded. A transient failure or crash leaves the row {@code PENDING} with
 * its original retry schedule, so the delayed sweeper owns the retry budget.
 */
@Component
public class AfterCommitDispatcher {

    private static final Logger log = LoggerFactory.getLogger(AfterCommitDispatcher.class);
    private static final String PENDING = "PENDING";

    private final OutboxEventRepository outbox;
    private final OutboxTaskDeliverer sweeper;
    private final TaskExecutor executor;
    private final boolean asyncEnabled;

    public AfterCommitDispatcher(
            OutboxEventRepository outbox,
            OutboxTaskDeliverer sweeper,
            @Qualifier("outboxDispatcherExecutor") TaskExecutor executor,
            @Value("${outbox.after-commit.async-enabled:true}") boolean asyncEnabled) {
        this.outbox = outbox;
        this.sweeper = sweeper;
        this.executor = executor;
        this.asyncEnabled = asyncEnabled;
    }

    /**
     * Schedules the first delivery attempt after commit.
     *
     * <p>Production runs the attempt on the dispatcher executor so the request thread can release
     * its order lock first. Tests disable async so they can assert the outcome immediately.
     *
     * @param outboxId outbox row identifier
     */
    public void dispatchAfterCommitAsync(long outboxId) {
        if (!asyncEnabled) {
            dispatchAfterCommit(outboxId);
            return;
        }
        executor.execute(() -> dispatchAfterCommit(outboxId));
    }

    /**
     * Dispatches one row after its business transaction commits.
     *
     * @param outboxId outbox row identifier
     */
    public void dispatchAfterCommit(long outboxId) {
        OutboxEventEntity row = outbox.findById(outboxId).orElse(null);
        if (row == null || !PENDING.equals(row.getStatus())) {
            return;
        }
        try {
            sweeper.deliverOnce(row);
        } catch (RuntimeException ex) {
            log.warn("After-commit delivery failed for outbox row {}", outboxId, ex);
        }
    }
}
