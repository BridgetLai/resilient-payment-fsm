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
import java.time.Clock;
import java.util.Objects;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** Demo-only simulation and trace support for the cashier POS page. */
@Service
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
        OrderEntity order = requireOrder(orderNo);
        String eventId = "demo-" + UUID.randomUUID();
        PaymentEventPayload payload =
                new PaymentEventPayload(
                        eventId,
                        success ? OrderEvent.PAY_SUCCESS : OrderEvent.PAY_FAILED,
                        order.getChannelMerchantId(),
                        order.getOrderNo(),
                        order.getChannelTxId(),
                        success
                                ? new Money(order.getCurrency(), order.getOrderAmountMinor())
                                : null,
                        success ? clock.instant() : null,
                        success ? null : "DEMO_DECLINED");
        callbacks.store(eventId, payload.eventType().name(), toJson(payload));

        TransitionResult result = null;
        String outcome;
        try {
            result =
                    success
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
        RefundOrderEntity refund =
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
        String eventId = "demo-" + UUID.randomUUID();
        RefundFailureKind effectiveKind =
                failureKind == null ? RefundFailureKind.NON_RETRYABLE : failureKind;
        RefundEventPayload payload =
                success
                        ? new RefundEventPayload(
                                eventId,
                                OrderEvent.REFUND_CALLBACK_SUCCESS,
                                order.getChannelMerchantId(),
                                order.getOrderNo(),
                                refundId,
                                new Money(order.getCurrency(), refund.getAmountMinor()),
                                null,
                                clock.instant(),
                                null)
                        : new RefundEventPayload(
                                eventId,
                                OrderEvent.REFUND_CALLBACK_FAILED,
                                order.getChannelMerchantId(),
                                order.getOrderNo(),
                                refundId,
                                null,
                                effectiveKind == RefundFailureKind.RETRYABLE
                                        ? "DEMO_RETRYABLE"
                                        : "DEMO_NON_RETRYABLE",
                                clock.instant(),
                                effectiveKind);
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
}
