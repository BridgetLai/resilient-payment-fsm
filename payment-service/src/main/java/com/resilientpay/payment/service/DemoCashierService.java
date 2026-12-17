package com.resilientpay.payment.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.resilientpay.payment.domain.context.PaymentEventPayload;
import com.resilientpay.payment.domain.context.RefundEventPayload;
import com.resilientpay.payment.domain.money.Money;
import com.resilientpay.payment.domain.order.OrderEvent;
import com.resilientpay.payment.domain.order.OrderState;
import com.resilientpay.payment.domain.refund.RefundFailureKind;
import com.resilientpay.payment.fsm.TransitionKind;
import com.resilientpay.payment.fsm.TransitionOutcome;
import com.resilientpay.payment.persistence.entity.OrderEntity;
import com.resilientpay.payment.persistence.entity.RefundOrderEntity;
import com.resilientpay.payment.persistence.repository.OrderRepository;
import com.resilientpay.payment.persistence.repository.RefundOrderRepository;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** Demo-only simulation and trace support for the cashier POS page. */
@Service
@Profile("demo")
public class DemoCashierService {

    private static final String OUTCOME_PROCESSED = "PROCESSED";
    private static final String OUTCOME_DUPLICATE = "DUPLICATE";
    private static final String OUTCOME_ANOMALY = "ANOMALY";
    private static final String OUTCOME_UNKNOWN_ORDER = "UNKNOWN_ORDER";
    private static final String OUTCOME_DEFERRED = "DEFERRED";

    private final OrderRepository orders;
    private final RefundOrderRepository refunds;
    private final PaymentService payments;
    private final RefundService refundService;
    private final WebhookCallbackService callbacks;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final JdbcTemplate jdbc;

    public DemoCashierService(
            OrderRepository orders,
            RefundOrderRepository refunds,
            PaymentService payments,
            RefundService refundService,
            WebhookCallbackService callbacks,
            ObjectMapper objectMapper,
            Clock clock,
            JdbcTemplate jdbc) {
        this.orders = Objects.requireNonNull(orders, "orders");
        this.refunds = Objects.requireNonNull(refunds, "refunds");
        this.payments = Objects.requireNonNull(payments, "payments");
        this.refundService = Objects.requireNonNull(refundService, "refundService");
        this.callbacks = Objects.requireNonNull(callbacks, "callbacks");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
    }

    /**
     * Simulates a verified gateway payment callback for the order.
     *
     * @param orderNo merchant order number
     * @param success whether the simulated callback is PAY_SUCCESS rather than PAY_FAILED
     * @return resulting order status, callback id, and processing outcome
     */
    public SimulationResult simulatePayment(String orderNo, boolean success) {
        return simulateCallback(
                orderNo,
                new CallbackSpec(
                        success ? "PAY_SUCCESS" : "PAY_FAILED",
                        null,
                        null,
                        null,
                        null,
                        null,
                        null));
    }

    /**
     * Simulates a verified gateway refund callback for an existing refund row.
     *
     * @param orderNo merchant order number
     * @param refundId refund identifier belonging to the order
     * @param success whether the simulated callback is success rather than failure
     * @param failureKind failure classification for a failed callback, defaulting to non-retryable
     * @return resulting order status, callback id, and processing outcome
     */
    public SimulationResult simulateRefund(
            String orderNo, String refundId, boolean success, RefundFailureKind failureKind) {
        OrderEntity order = requireOrder(orderNo);
        refunds.findByOrderId(order.getId()).stream()
                .filter(candidate -> Objects.equals(candidate.getRefundId(), refundId))
                .findFirst()
                .orElseThrow(
                        () ->
                                new IllegalArgumentException(
                                        "Unknown refund "
                                                + refundId
                                                + " for order "
                                                + orderNo));
        return simulateCallback(
                orderNo,
                new CallbackSpec(
                        success ? "REFUND_CALLBACK_SUCCESS" : "REFUND_CALLBACK_FAILED",
                        refundId,
                        null,
                        null,
                        null,
                        null,
                        failureKind));
    }

    /**
     * Simulates a verified gateway callback with optional payload overrides for demo scenarios.
     *
     * @param orderNo merchant order number
     * @param spec callback type and optional merchant, transaction id, amount, refund id, or
     *     failure overrides
     * @return resulting order status, callback id, and processing outcome
     */
    public SimulationResult simulateCallback(String orderNo, CallbackSpec spec) {
        Objects.requireNonNull(spec, "spec");
        if (spec.type() == null || spec.type().isBlank()) {
            throw new IllegalArgumentException("Callback type is required");
        }
        OrderEvent event;
        try {
            event = OrderEvent.valueOf(spec.type());
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("Unsupported callback type: " + spec.type());
        }
        OrderEntity order = requireOrder(orderNo);
        if (event == OrderEvent.PAY_SUCCESS || event == OrderEvent.PAY_FAILED) {
            boolean success = event == OrderEvent.PAY_SUCCESS;
            String eventId = "demo-" + UUID.randomUUID();
            long amountMinor =
                    spec.amountMinor() != null
                            ? spec.amountMinor()
                            : order.getOrderAmountMinor();
            PaymentEventPayload payload =
                    new PaymentEventPayload(
                            eventId,
                            event,
                            textOr(spec.merchantId(), order.getChannelMerchantId()),
                            order.getOrderNo(),
                            textOr(spec.channelTxId(), order.getChannelTxId()),
                            success ? new Money(order.getCurrency(), amountMinor) : null,
                            success ? clock.instant() : null,
                            success ? null : textOr(spec.failureCode(), "DEMO_DECLINED"));
            return dispatchPayment(orderNo, eventId, payload);
        }
        if (event == OrderEvent.REFUND_CALLBACK_SUCCESS
                || event == OrderEvent.REFUND_CALLBACK_FAILED) {
            if (spec.refundId() == null || spec.refundId().isBlank()) {
                throw new IllegalArgumentException("refundId is required for refund callbacks");
            }
            boolean success = event == OrderEvent.REFUND_CALLBACK_SUCCESS;
            String eventId = "demo-" + UUID.randomUUID();
            Optional<RefundOrderEntity> refund =
                    refunds.findByOrderId(order.getId()).stream()
                            .filter(
                                    candidate ->
                                            Objects.equals(
                                                    candidate.getRefundId(), spec.refundId()))
                            .findFirst();
            long fallbackAmount =
                    order.getPaidAmountMinor() != null
                            ? order.getPaidAmountMinor()
                            : order.getOrderAmountMinor();
            long settledAmount =
                    spec.amountMinor() != null
                            ? spec.amountMinor()
                            : refund.map(RefundOrderEntity::getAmountMinor)
                                    .orElse(fallbackAmount);
            RefundFailureKind effectiveKind =
                    spec.failureKind() == null
                            ? RefundFailureKind.NON_RETRYABLE
                            : spec.failureKind();
            RefundEventPayload payload =
                    new RefundEventPayload(
                            eventId,
                            event,
                            textOr(spec.merchantId(), order.getChannelMerchantId()),
                            order.getOrderNo(),
                            spec.refundId(),
                            success ? new Money(order.getCurrency(), settledAmount) : null,
                            success
                                    ? null
                                    : textOr(
                                            spec.failureCode(),
                                            effectiveKind == RefundFailureKind.RETRYABLE
                                                    ? "DEMO_RETRYABLE"
                                                    : "DEMO_NON_RETRYABLE"),
                            clock.instant(),
                            success ? null : effectiveKind);
            return dispatchRefund(orderNo, eventId, payload);
        }
        throw new IllegalArgumentException("Unsupported callback type: " + spec.type());
    }

    private SimulationResult dispatchPayment(
            String orderNo, String eventId, PaymentEventPayload payload) {
        callbacks.store(eventId, payload.eventType().name(), toJson(payload));
        TransitionResult result = null;
        String outcome;
        try {
            result =
                    payload.eventType() == OrderEvent.PAY_SUCCESS
                            ? payments.onPaySuccess(payload)
                            : payments.onPayFailed(payload);
            outcome = outcome(result);
        } catch (OrderNotFoundException ex) {
            outcome = OUTCOME_UNKNOWN_ORDER;
        } catch (RuntimeException ex) {
            outcome = OUTCOME_DEFERRED;
        }
        callbacks.markProcessed(eventId, outcome);
        return result(orderNo, result, eventId, outcome);
    }

    private SimulationResult dispatchRefund(
            String orderNo, String eventId, RefundEventPayload payload) {
        callbacks.store(eventId, payload.eventType().name(), toJson(payload));
        TransitionResult result = null;
        String outcome;
        try {
            result = refundService.onRefundCallback(payload);
            outcome = outcome(result);
        } catch (OrderNotFoundException ex) {
            outcome = OUTCOME_UNKNOWN_ORDER;
        } catch (RuntimeException ex) {
            outcome = OUTCOME_DEFERRED;
        }
        callbacks.markProcessed(eventId, outcome);
        return result(orderNo, result, eventId, outcome);
    }

    private static String textOr(String value, String fallback) {
        return value != null && !value.isBlank() ? value : fallback;
    }

    /**
     * Returns the outbox, audit, and callback trace for one order.
     *
     * @param orderNo merchant order number
     * @return read-only trace scoped to the order
     */
    public OrderTrace trace(String orderNo) {
        OrderEntity order = requireOrder(orderNo);
        String aggregateId = Long.toString(order.getId());
        List<GatewayOutboxRow> gatewayOutbox =
                jdbc.query(
                        """
                        SELECT id, task_type, status, retry_count, payload, last_error,
                               created_at, updated_at
                          FROM t_gateway_outbox
                         WHERE aggregate_type = 'ORDER' AND aggregate_id = ?
                         ORDER BY id
                        """,
                        (rs, rowNum) ->
                                new GatewayOutboxRow(
                                        rs.getLong("id"),
                                        rs.getString("task_type"),
                                        rs.getString("status"),
                                        rs.getInt("retry_count"),
                                        rs.getString("payload"),
                                        rs.getString("last_error"),
                                        instant(rs, "created_at"),
                                        instant(rs, "updated_at")),
                        aggregateId);
        List<AuditOutboxRow> auditOutbox =
                jdbc.query(
                        """
                        SELECT id, event_id, event_type, status, retry_count, payload,
                               created_at, updated_at
                          FROM t_audit_outbox
                         WHERE aggregate_type = 'ORDER' AND aggregate_id = ?
                         ORDER BY id
                        """,
                        (rs, rowNum) ->
                                new AuditOutboxRow(
                                        rs.getLong("id"),
                                        rs.getString("event_id"),
                                        rs.getString("event_type"),
                                        rs.getString("status"),
                                        rs.getInt("retry_count"),
                                        rs.getString("payload"),
                                        instant(rs, "created_at"),
                                        instant(rs, "updated_at")),
                        aggregateId);
        List<AuditLogRow> auditLog =
                jdbc.query(
                        """
                        SELECT id, `event`, from_state, to_state, outcome, actor, detail,
                               created_at
                          FROM t_audit_log
                         WHERE aggregate_type = 'ORDER' AND aggregate_id = ?
                         ORDER BY id
                        """,
                        (rs, rowNum) ->
                                new AuditLogRow(
                                        rs.getLong("id"),
                                        rs.getString("event"),
                                        rs.getString("from_state"),
                                        rs.getString("to_state"),
                                        rs.getString("outcome"),
                                        rs.getString("actor"),
                                        rs.getString("detail"),
                                        instant(rs, "created_at")),
                        aggregateId);
        List<CallbackRow> callbacksForOrder =
                jdbc.query(
                        """
                        SELECT callback_id, event_type, processing_outcome, received_at
                          FROM t_webhook_callback
                         WHERE JSON_UNQUOTE(JSON_EXTRACT(raw_payload, '$.orderNo')) = ?
                         ORDER BY id
                        """,
                        (rs, rowNum) ->
                                new CallbackRow(
                                        rs.getString("callback_id"),
                                        rs.getString("event_type"),
                                        rs.getString("processing_outcome"),
                                        instant(rs, "received_at")),
                        orderNo);
        return new OrderTrace(orderNo, gatewayOutbox, auditOutbox, auditLog, callbacksForOrder);
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp timestamp = rs.getTimestamp(column);
        return timestamp == null ? null : timestamp.toInstant();
    }

    private OrderEntity requireOrder(String orderNo) {
        return orders
                .findByOrderNo(orderNo)
                .orElseThrow(() -> new OrderNotFoundException(orderNo));
    }

    private SimulationResult result(
            String orderNo, TransitionResult result, String eventId, String outcome) {
        if (result == null) {
            return new SimulationResult(
                    orderNo, requireOrder(orderNo).getStatus(), false, eventId, outcome);
        }
        return new SimulationResult(
                orderNo, result.status(), result.duplicate(), eventId, outcome);
    }

    private static String outcome(TransitionResult result) {
        if (result.decision().outcome() == TransitionOutcome.REJECT
                || result.decision().kind() == TransitionKind.ANOMALY_ALERT) {
            return OUTCOME_ANOMALY;
        }
        return result.duplicate() ? OUTCOME_DUPLICATE : OUTCOME_PROCESSED;
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Could not serialize demo callback payload", ex);
        }
    }

    /** Result of one simulated callback. */
    public record SimulationResult(
            String orderNo,
            OrderState resultingStatus,
            boolean duplicate,
            String callbackId,
            String outcome) {}

    /** Callback type and optional overrides for one demo callback simulation. */
    public record CallbackSpec(
            String type,
            String refundId,
            Long amountMinor,
            String merchantId,
            String channelTxId,
            String failureCode,
            RefundFailureKind failureKind) {}

    /** Read-only trace of the durable artifacts written for one order. */
    public record OrderTrace(
            String orderNo,
            List<GatewayOutboxRow> gatewayOutbox,
            List<AuditOutboxRow> auditOutbox,
            List<AuditLogRow> auditLog,
            List<CallbackRow> callbacks) {}

    /** One gateway outbox row. */
    public record GatewayOutboxRow(
            long id,
            String taskType,
            String status,
            int retryCount,
            String payload,
            String lastError,
            Instant createdAt,
            Instant updatedAt) {}

    /** One audit outbox row. */
    public record AuditOutboxRow(
            long id,
            String eventId,
            String eventType,
            String status,
            int retryCount,
            String payload,
            Instant createdAt,
            Instant updatedAt) {}

    /** One materialized audit log row. */
    public record AuditLogRow(
            long id,
            String event,
            String fromState,
            String toState,
            String outcome,
            String actor,
            String detail,
            Instant createdAt) {}

    /** One stored callback row scoped to the order. */
    public record CallbackRow(
            String callbackId, String eventType, String processingOutcome, Instant receivedAt) {}
}
