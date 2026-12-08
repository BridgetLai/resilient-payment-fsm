package com.resilientpay.payment.outbox;

import com.resilientpay.payment.inventory.InventoryClient;
import com.resilientpay.payment.inventory.InventoryRequest;
import com.resilientpay.payment.inventory.InventoryResult;
import com.resilientpay.payment.persistence.entity.InventoryCommandEntity;
import com.resilientpay.payment.persistence.entity.OrderEntity;
import com.resilientpay.payment.persistence.entity.OrderItemEntity;
import com.resilientpay.payment.persistence.repository.InventoryCommandRepository;
import com.resilientpay.payment.persistence.repository.OrderItemRepository;
import com.resilientpay.payment.persistence.repository.OrderRepository;
import com.resilientpay.payment.service.AlertSink;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Delivers pending inventory commands to the external inventory system.
 *
 * <p>The local store pool is the offline edge lease; this processor owns propagation to the central
 * inventory service. Delivery is at-least-once and idempotent through the command's
 * {@code action:orderId:itemId} key. A retryable failure backs off; a non-retryable rejection or
 * retry exhaustion dead-letters and raises an operations alert. Commands for one order are
 * processed in id order, and a failed command blocks later commands for the same order.
 */
@Component
public class InventoryCommandProcessor {

    /** Alert code raised when an inventory command is dead-lettered. */
    public static final String INVENTORY_COMMAND_DEAD_LETTER =
            "INVENTORY_COMMAND_DEAD_LETTER";

    static final int MAX_RETRY_COUNT = 6;
    static final Duration BASE_DELAY = Duration.ofSeconds(10);
    static final Duration MAX_BACKOFF = Duration.ofMinutes(10);

    private static final Logger log = LoggerFactory.getLogger(InventoryCommandProcessor.class);
    private static final String PENDING = "PENDING";
    private static final String DEAD_LETTER = "DEAD_LETTER";
    private static final String RESERVE = "RESERVE";
    private static final String CONSUME = "CONSUME";
    private static final String RELEASE = "RELEASE";

    private final InventoryCommandRepository commands;
    private final OrderRepository orders;
    private final OrderItemRepository orderItems;
    private final InventoryClient client;
    private final AlertSink alerts;
    private final Clock clock;
    private final TransactionTemplate transactions;

    public InventoryCommandProcessor(
            InventoryCommandRepository commands,
            OrderRepository orders,
            OrderItemRepository orderItems,
            InventoryClient client,
            AlertSink alerts,
            Clock clock,
            PlatformTransactionManager transactionManager) {
        this.commands = Objects.requireNonNull(commands, "commands");
        this.orders = Objects.requireNonNull(orders, "orders");
        this.orderItems = Objects.requireNonNull(orderItems, "orderItems");
        this.client = Objects.requireNonNull(client, "client");
        this.alerts = Objects.requireNonNull(alerts, "alerts");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.transactions =
                new TransactionTemplate(
                        Objects.requireNonNull(transactionManager, "transactionManager"));
        this.transactions.setPropagationBehavior(
                TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /** Processes every due pending inventory command whose predecessors are resolved. */
    public void sweep() {
        Instant now = clock.instant();
        List<InventoryCommandEntity> due =
                commands.findByStatusAndNextRetryAtLessThanEqualOrderByIdAsc(PENDING, now);
        Set<Long> blockedOrders = new HashSet<>();
        for (InventoryCommandEntity command : due) {
            long orderId = command.getOrder().getId();
            if (blockedOrders.contains(orderId)) {
                continue;
            }
            if (hasEarlierDeadLetter(orderId, command.getId())) {
                // A predecessor failed definitively; later commands for this item cannot proceed.
                deadLetter(command, "PREDECESSOR_DEAD_LETTER");
                blockedOrders.add(orderId);
                continue;
            }
            if (hasEarlierPending(orderId, command.getId())) {
                // A reserve/consume earlier in the chain has not been delivered yet.
                blockedOrders.add(orderId);
                continue;
            }
            Outcome outcome = processOne(command, now);
            if (outcome != Outcome.SENT) {
                blockedOrders.add(orderId);
            }
        }
    }

    private Outcome processOne(InventoryCommandEntity command, Instant now) {
        if (command.getRetryCount() >= MAX_RETRY_COUNT) {
            deadLetter(command, "INVENTORY_RETRIES_EXHAUSTED");
            return Outcome.DEAD_LETTER;
        }

        OrderEntity order = orders.findById(command.getOrder().getId()).orElse(null);
        OrderItemEntity item = orderItems.findById(command.getItemId()).orElse(null);
        if (order == null || item == null) {
            deadLetter(command, "UNKNOWN_INVENTORY_AGGREGATE");
            return Outcome.DEAD_LETTER;
        }

        InventoryRequest request =
                new InventoryRequest(
                        command.getIdempotencyKey(),
                        order.getOrderNo(),
                        order.getStoreId(),
                        command.getItemId(),
                        item.getSku(),
                        item.getQty());
        InventoryResult result = deliver(command.getCommandType(), request);

        return switch (result.ack()) {
            case ACKED -> {
                markSent(command);
                yield Outcome.SENT;
            }
            case RETRYABLE -> {
                recordFailure(command, now, result.failureCode());
                yield Outcome.RETRYABLE;
            }
            case REJECTED -> {
                deadLetter(command, result.failureCode());
                yield Outcome.DEAD_LETTER;
            }
        };
    }

    private InventoryResult deliver(String commandType, InventoryRequest request) {
        try {
            return switch (commandType) {
                case RESERVE -> client.reserve(request);
                case CONSUME -> client.consume(request);
                case RELEASE -> client.release(request);
                default -> InventoryResult.rejected("UNKNOWN_INVENTORY_COMMAND");
            };
        } catch (RuntimeException ex) {
            return InventoryResult.retryable(message(ex));
        }
    }

    private void recordFailure(
            InventoryCommandEntity command, Instant now, String failureCode) {
        int nextRetryCount = command.getRetryCount() + 1;
        String error = failureCode == null ? "INVENTORY_RETRYABLE_FAILURE" : failureCode;
        if (nextRetryCount >= MAX_RETRY_COUNT) {
            deadLetter(command, error);
            return;
        }
        Instant nextRetryAt = now.plus(backoff(nextRetryCount));
        transactions.executeWithoutResult(
                status ->
                        commands.recordFailure(
                                command.getId(),
                                command.getVersion(),
                                nextRetryCount,
                                nextRetryAt,
                                truncate(error)));
    }

    private void markSent(InventoryCommandEntity command) {
        transactions.executeWithoutResult(
                status -> commands.markSent(command.getId(), command.getVersion()));
    }

    private void deadLetter(InventoryCommandEntity command, String error) {
        String message = error == null ? "INVENTORY_COMMAND_REJECTED" : error;
        transactions.executeWithoutResult(
                status ->
                        commands.markDeadLetter(
                                command.getId(), command.getVersion(), truncate(message)));
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("commandId", command.getId());
        detail.put("orderId", command.getOrder().getId());
        detail.put("itemId", command.getItemId());
        detail.put("commandType", command.getCommandType());
        detail.put("error", message);
        alerts.raise(INVENTORY_COMMAND_DEAD_LETTER, detail);
        log.error(
                "Inventory command {} ({}) dead-lettered: {}",
                command.getId(),
                command.getCommandType(),
                message);
    }

    private boolean hasEarlierPending(long orderId, long commandId) {
        return commands.findByOrderId(orderId).stream()
                .anyMatch(
                        candidate ->
                                candidate.getId() < commandId
                                        && PENDING.equals(candidate.getStatus()));
    }

    private boolean hasEarlierDeadLetter(long orderId, long commandId) {
        return commands.findByOrderId(orderId).stream()
                .anyMatch(
                        candidate ->
                                candidate.getId() < commandId
                                        && DEAD_LETTER.equals(candidate.getStatus()));
    }

    static Duration backoff(int retryCount) {
        long seconds = BASE_DELAY.toSeconds() * (1L << retryCount);
        return Duration.ofSeconds(Math.min(seconds, MAX_BACKOFF.toSeconds()));
    }

    private static String truncate(String value) {
        if (value == null) {
            return null;
        }
        return value.length() <= 1024 ? value : value.substring(0, 1024);
    }

    private static String message(RuntimeException ex) {
        return ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
    }

    private enum Outcome {
        SENT,
        RETRYABLE,
        DEAD_LETTER
    }
}
