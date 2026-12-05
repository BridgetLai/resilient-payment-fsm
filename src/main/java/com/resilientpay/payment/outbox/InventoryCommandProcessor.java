package com.resilientpay.payment.outbox;

import com.resilientpay.payment.persistence.entity.InventoryCommandEntity;
import com.resilientpay.payment.persistence.repository.InventoryCommandRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Acknowledges due inventory commands.
 *
 * <p>The local store pool already reflected each {@code RESERVE}, {@code CONSUME}, or
 * {@code RELEASE} in the business transaction. This processor delivers the matching command to
 * the downstream inventory channel; in this reference implementation the channel is local, so a
 * due command is acknowledged as {@code SENT}. Rows at the retry limit are dead-lettered.
 */
@Component
public class InventoryCommandProcessor {

    static final int MAX_RETRY_COUNT = 6;
    private static final String PENDING = "PENDING";

    private final InventoryCommandRepository commands;
    private final Clock clock;
    private final TransactionTemplate transactions;

    public InventoryCommandProcessor(
            InventoryCommandRepository commands,
            Clock clock,
            PlatformTransactionManager transactionManager) {
        this.commands = Objects.requireNonNull(commands, "commands");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.transactions =
                new TransactionTemplate(
                        Objects.requireNonNull(transactionManager, "transactionManager"));
    }

    /** Processes every pending inventory command whose next attempt is due. */
    public void sweep() {
        Instant now = clock.instant();
        for (InventoryCommandEntity command :
                commands.findByStatusAndNextRetryAtLessThanEqual(PENDING, now)) {
            processOne(command);
        }
    }

    /**
     * Acknowledges or dead-letters one command.
     *
     * @param command inventory command to process
     */
    public void processOne(InventoryCommandEntity command) {
        if (command == null || !PENDING.equals(command.getStatus())) {
            return;
        }
        if (command.getRetryCount() >= MAX_RETRY_COUNT) {
            transactions.executeWithoutResult(
                    status ->
                            commands.markDeadLetter(
                                    command.getId(),
                                    command.getVersion(),
                                    "INVENTORY_RETRIES_EXHAUSTED"));
            return;
        }
        transactions.executeWithoutResult(
                status -> commands.markSent(command.getId(), command.getVersion()));
    }
}
