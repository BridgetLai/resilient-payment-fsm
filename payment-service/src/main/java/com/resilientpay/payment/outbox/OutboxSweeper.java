package com.resilientpay.payment.outbox;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.resilientpay.payment.fsm.TransitionKind;
import com.resilientpay.payment.fsm.TransitionOutcome;
import com.resilientpay.payment.gateway.GatewayRefundResult;
import com.resilientpay.payment.gateway.PaymentGatewayClient;
import com.resilientpay.payment.persistence.entity.OrderEntity;
import com.resilientpay.payment.persistence.entity.OutboxEventEntity;
import com.resilientpay.payment.persistence.repository.OrderRepository;
import com.resilientpay.payment.persistence.repository.OutboxEventRepository;
import com.resilientpay.payment.service.AlertSink;
import com.resilientpay.payment.service.OutboxService;
import com.resilientpay.payment.service.PaymentPipeline;
import com.resilientpay.payment.service.ReconciliationService;
import com.resilientpay.payment.service.RefundService;
import com.resilientpay.payment.service.TransitionResult;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Delivers pending gateway outbox tasks with bounded exponential backoff.
 *
 * <p>Every failed sweep increments the retry count. A row at the retry limit is dead-lettered and
 * handled by task type: a refund becomes manual, a status check keeps its order reconcilable, and
 * a close order schedules reconciliation for the T+1 report. Gateway calls remain outside every
 * order lock.
 */
@Component
public class OutboxSweeper implements OutboxTaskDeliverer {

    /** Alert code raised when a close-order task cannot be delivered. */
    public static final String CLOSE_ORDER_EXHAUSTED = "CLOSE_ORDER_EXHAUSTED";

    /** Alert code raised when a status-check task cannot be delivered. */
    public static final String STATUS_CHECK_EXHAUSTED = "STATUS_CHECK_EXHAUSTED";

    static final int MAX_RETRY_COUNT = 6;
    static final Duration BASE_DELAY = Duration.ofSeconds(10);
    static final Duration MAX_BACKOFF = Duration.ofMinutes(10);

    private static final Logger log = LoggerFactory.getLogger(OutboxSweeper.class);
    private static final String PENDING = "PENDING";
    private static final String REFUND = "REFUND";
    private static final String STATUS_CHECK = "STATUS_CHECK";
    private static final String CLOSE_ORDER = "CLOSE_ORDER";
    private static final String RETRIES_EXHAUSTED = "RETRIES_EXHAUSTED";
    private static final String UNKNOWN_TASK = "UNKNOWN_TASK";

    private final OutboxEventRepository outbox;
    private final OutboxService outboxService;
    private final ChannelTaskDispatcher dispatcher;
    private final CloseOrderProcessor closeOrderProcessor;
    private final ReconciliationService reconciliation;
    private final RefundService refunds;
    private final OrderRepository orders;
    private final PaymentGatewayClient gateway;
    private final AlertSink alerts;
    private final Clock clock;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transactions;

    public OutboxSweeper(
            OutboxEventRepository outbox,
            OutboxService outboxService,
            ChannelTaskDispatcher dispatcher,
            CloseOrderProcessor closeOrderProcessor,
            ReconciliationService reconciliation,
            RefundService refunds,
            OrderRepository orders,
            PaymentGatewayClient gateway,
            AlertSink alerts,
            Clock clock,
            ObjectMapper objectMapper,
            PlatformTransactionManager transactionManager) {
        this.outbox = Objects.requireNonNull(outbox, "outbox");
        this.outboxService = Objects.requireNonNull(outboxService, "outboxService");
        this.dispatcher = Objects.requireNonNull(dispatcher, "dispatcher");
        this.closeOrderProcessor =
                Objects.requireNonNull(closeOrderProcessor, "closeOrderProcessor");
        this.reconciliation = Objects.requireNonNull(reconciliation, "reconciliation");
        this.refunds = Objects.requireNonNull(refunds, "refunds");
        this.orders = Objects.requireNonNull(orders, "orders");
        this.gateway = Objects.requireNonNull(gateway, "gateway");
        this.alerts = Objects.requireNonNull(alerts, "alerts");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
        this.transactions =
                new TransactionTemplate(
                        Objects.requireNonNull(transactionManager, "transactionManager"));
        // Marking runs from the after-commit callback, where the business transaction has already
        // committed but its resources are still bound to the thread.
        this.transactions.setPropagationBehavior(
                TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /**
     * Processes every pending row whose next attempt is due.
     *
     * <p>Rows are grouped by the order's channel and dispatched per channel, so a channel whose
     * gateway is slow or whose pool is saturated cannot delay delivery for another channel.
     */
    public void sweep() {
        Instant now = clock.instant();
        dispatcher.dispatch(
                outbox.findByStatusAndNextRetryAtLessThanEqual(PENDING, now),
                this::channelOf,
                this::processOne);
    }

    private String channelOf(OutboxEventEntity row) {
        try {
            String orderNo = text(payload(row), "orderNo");
            if (orderNo == null) {
                return null;
            }
            return orders.findByOrderNo(orderNo).map(OrderEntity::getChannel).orElse(null);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /**
     * Processes one row with full sweep semantics: delivery, backoff, or dead-letter.
     *
     * @param row outbox row to process
     */
    public void processOne(OutboxEventEntity row) {
        if (row == null || !PENDING.equals(row.getStatus())) {
            return;
        }
        if (row.getRetryCount() >= MAX_RETRY_COUNT) {
            deadLetter(row, RETRIES_EXHAUSTED, true);
            return;
        }

        Delivery delivery = deliver(row);
        switch (delivery.outcome()) {
            case DELIVERED -> markSent(row);
            case RETRYABLE -> recordRetryableFailure(row, delivery.error());
            case DEAD_LETTER -> deadLetter(row, delivery.error(), false);
        }
    }

    /**
     * Attempts one delivery without changing the retry schedule on failure.
     *
     * <p>This is the after-commit channel: only success is recorded, so a crash or transient
     * failure leaves the row pending for the delayed sweep.
     *
     * @param row outbox row to deliver
     * @return delivery outcome
     */
    @Override
    public OutboxDeliveryOutcome deliverOnce(OutboxEventEntity row) {
        if (row == null || !PENDING.equals(row.getStatus())) {
            return OutboxDeliveryOutcome.DELIVERED;
        }
        if (row.getRetryCount() >= MAX_RETRY_COUNT) {
            return OutboxDeliveryOutcome.DEAD_LETTER;
        }
        Delivery delivery = deliver(row);
        if (delivery.outcome() == OutboxDeliveryOutcome.DELIVERED) {
            markSent(row);
        }
        return delivery.outcome();
    }

    private Delivery deliver(OutboxEventEntity row) {
        try {
            return switch (row.getTaskType()) {
                case REFUND -> deliverRefund(row);
                case STATUS_CHECK -> deliverStatusCheck(row);
                case CLOSE_ORDER ->
                        new Delivery(closeOrderProcessor.process(row), null);
                default -> new Delivery(
                        OutboxDeliveryOutcome.DEAD_LETTER,
                        UNKNOWN_TASK + ": " + row.getTaskType());
            };
        } catch (RuntimeException ex) {
            return new Delivery(OutboxDeliveryOutcome.RETRYABLE, message(ex));
        }
    }

    private Delivery deliverRefund(OutboxEventEntity row) {
        Map<String, Object> payload = payload(row);
        String orderNo = text(payload, "orderNo");
        String refundId = text(payload, "refundId");
        long amountMinor = number(payload, "refundAmountMinor");
        OrderEntity order = requireOrder(orderNo);

        GatewayRefundResult result =
                gateway.refund(
                        new com.resilientpay.payment.gateway.RefundCommand(
                                orderNo, refundId, amountMinor, order.getCurrency()));
        return switch (result.acceptance()) {
            case ACCEPTED -> new Delivery(OutboxDeliveryOutcome.DELIVERED, null);
            case RETRYABLE_FAILURE ->
                    new Delivery(OutboxDeliveryOutcome.RETRYABLE, result.failureCode());
            case NON_RETRYABLE_REJECTION ->
                    new Delivery(OutboxDeliveryOutcome.DEAD_LETTER, result.failureCode());
        };
    }

    private Delivery deliverStatusCheck(OutboxEventEntity row) {
        String orderNo = text(payload(row), "orderNo");
        TransitionResult result = reconciliation.statusCheck(orderNo);
        if (result.decision().outcome() == TransitionOutcome.REJECT
                || result.decision().kind() == TransitionKind.RETRYABLE) {
            return new Delivery(OutboxDeliveryOutcome.RETRYABLE, result.decision().reason());
        }
        return new Delivery(OutboxDeliveryOutcome.DELIVERED, null);
    }

    private void recordRetryableFailure(OutboxEventEntity row, String error) {
        int nextRetryCount = row.getRetryCount() + 1;
        if (nextRetryCount >= MAX_RETRY_COUNT) {
            deadLetter(row, error == null ? RETRIES_EXHAUSTED : error, true);
            return;
        }
        Instant nextRetryAt = clock.instant().plus(backoff(nextRetryCount));
        transactions.executeWithoutResult(
                status ->
                        outbox.recordFailure(
                                row.getId(),
                                row.getVersion(),
                                nextRetryCount,
                                nextRetryAt,
                                truncate(error)));
    }

    private void markSent(OutboxEventEntity row) {
        transactions.executeWithoutResult(
                status -> outbox.markSent(row.getId(), row.getVersion()));
    }

    private void deadLetter(OutboxEventEntity row, String error, boolean exhausted) {
        transactions.executeWithoutResult(
                status ->
                        outbox.markDeadLetter(
                                row.getId(), row.getVersion(), truncate(error)));
        try {
            handleFinalFailure(row, error, exhausted);
        } catch (RuntimeException ex) {
            log.error(
                    "Outbox row {} was dead-lettered but its follow-up failed",
                    row.getId(),
                    ex);
        }
    }

    private void handleFinalFailure(
            OutboxEventEntity row, String error, boolean exhausted) {
        Map<String, Object> payload = payload(row);
        String orderNo = text(payload, "orderNo");
        switch (row.getTaskType()) {
            case REFUND -> {
                String refundId = text(payload, "refundId");
                refunds.recordSubmissionFailure(
                        orderNo, refundId, error == null ? RETRIES_EXHAUSTED : error, exhausted);
            }
            case STATUS_CHECK -> {
                if (exhausted) {
                    reconciliation.statusCheckExhausted(orderNo);
                }
                long orderId = number(payload, "orderId");
                transactions.executeWithoutResult(
                        status -> orders.setNeedReconcile(orderId));
                alerts.raise(STATUS_CHECK_EXHAUSTED, detail(row, error));
            }
            case CLOSE_ORDER -> {
                long orderId = number(payload, "orderId");
                Map<String, Object> statusPayload = new LinkedHashMap<>();
                statusPayload.put("orderId", orderId);
                statusPayload.put("orderNo", orderNo);
                statusPayload.put("reason", error);
                transactions.executeWithoutResult(
                        status -> {
                            orders.setNeedReconcile(orderId);
                            outboxService.enqueue(
                                    "ORDER",
                                    orderId,
                                    STATUS_CHECK,
                                    statusPayload,
                                    clock.instant().plus(BASE_DELAY));
                        });
                alerts.raise(CLOSE_ORDER_EXHAUSTED, detail(row, error));
            }
            default -> alerts.raise(UNKNOWN_TASK, detail(row, error));
        }
    }

    private Map<String, Object> detail(OutboxEventEntity row, String error) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("outboxId", row.getId());
        detail.put("taskType", row.getTaskType());
        detail.put("error", error);
        return detail;
    }

    private OrderEntity requireOrder(String orderNo) {
        return orders.findByOrderNo(orderNo)
                .orElseThrow(() -> new IllegalArgumentException("Unknown order: " + orderNo));
    }

    private Map<String, Object> payload(OutboxEventEntity row) {
        try {
            return objectMapper.readValue(
                    row.getPayload(), new TypeReference<Map<String, Object>>() {});
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException(
                    "Could not read outbox payload " + row.getId(), ex);
        }
    }

    private static String text(Map<String, Object> payload, String key) {
        Object value = payload.get(key);
        if (value == null || value.toString().isBlank()) {
            throw new IllegalArgumentException("Outbox payload is missing " + key);
        }
        return value.toString();
    }

    private static long number(Map<String, Object> payload, String key) {
        Object value = payload.get(key);
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value != null) {
            return Long.parseLong(value.toString());
        }
        throw new IllegalArgumentException("Outbox payload is missing " + key);
    }

    static Duration backoff(int retryCount) {
        long seconds = BASE_DELAY.toSeconds() * (1L << retryCount);
        return Duration.ofSeconds(Math.min(seconds, MAX_BACKOFF.toSeconds()));
    }

    private static String truncate(String error) {
        if (error == null) {
            return null;
        }
        return error.length() <= 1024 ? error : error.substring(0, 1024);
    }

    private static String message(RuntimeException ex) {
        return ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
    }

    /** One delivery result plus the failure text used for the retry row. */
    private record Delivery(OutboxDeliveryOutcome outcome, String error) {

        Delivery {
            Objects.requireNonNull(outcome, "outcome");
        }
    }
}
