package com.resilientpay.payment.service;

import com.resilientpay.payment.domain.order.ObservationStatus;
import com.resilientpay.payment.domain.order.OrderEvent;
import com.resilientpay.payment.domain.order.OrderState;
import com.resilientpay.payment.gateway.GatewayPaymentObservation;
import com.resilientpay.payment.gateway.PaymentGatewayClient;
import com.resilientpay.payment.persistence.entity.OrderEntity;
import com.resilientpay.payment.persistence.repository.OrderRepository;
import java.util.Objects;
import org.springframework.stereotype.Service;

/**
 * Reconciles an order against the gateway's current payment state.
 *
 * <p>The observation is taken before the order lock and fed into the pipeline. For
 * {@code EXPIRED} and {@code FORCE_CLOSED} orders, a gateway-confirmed {@code CLOSED} observation
 * emits {@code RECONCILE_CONFIRMED_UNPAID} so the reconciliation flag is cleared; an
 * {@code UNPAID} observation leaves the gateway order open and keeps the flag. A paid result on a
 * terminal order enters {@code ABNORMAL_REFUNDING} through rule 16d.
 */
@Service
public class ReconciliationService {

    private final PaymentPipeline pipeline;
    private final OrderRepository orders;
    private final PaymentGatewayClient gateway;

    public ReconciliationService(
            PaymentPipeline pipeline,
            OrderRepository orders,
            PaymentGatewayClient gateway) {
        this.pipeline = Objects.requireNonNull(pipeline, "pipeline");
        this.orders = Objects.requireNonNull(orders, "orders");
        this.gateway = Objects.requireNonNull(gateway, "gateway");
    }

    /**
     * Performs one status check and applies the matching reconciliation event.
     *
     * @param orderNo merchant order number
     * @return resulting order state and FSM decision
     * @throws OrderNotFoundException when the order does not exist
     */
    /**
     * Applies rule 16f after the status-check outbox task exhausts its retry budget.
     *
     * <p>The observation is forced to unreachable so no further gateway call is made: the FSM
     * expires a stale {@code PAYING} order with reconciliation set, and keeps a terminal order in
     * place with reconciliation set.
     *
     * @param orderNo merchant order number
     * @return resulting order state and decision
     * @throws OrderNotFoundException when the order does not exist
     */
    public TransitionResult statusCheckExhausted(String orderNo) {
        orders.findByOrderNo(orderNo).orElseThrow(() -> new OrderNotFoundException(orderNo));
        return pipeline.handle(
                new TriggerCommand(
                        OrderEvent.STATUS_CHECK,
                        orderNo,
                        PaymentPipeline.toDomain(
                                GatewayPaymentObservation.unreachable(orderNo)),
                        null,
                        false,
                        false,
                        "scheduler",
                        null,
                        PaymentPipeline.MAX_RETRY_COUNT));
    }

    public TransitionResult statusCheck(String orderNo) {
        return statusCheckWithObservation(orderNo).result();
    }

    /**
     * Performs one status check and returns both the observation and the resulting order state.
     *
     * @param orderNo merchant order number
     * @return observation, resulting state, and reconciliation flag after the transition
     * @throws OrderNotFoundException when the order does not exist
     */
    public StatusCheckOutcome statusCheckWithObservation(String orderNo) {
        OrderEntity order =
                orders.findByOrderNo(orderNo)
                        .orElseThrow(() -> new OrderNotFoundException(orderNo));
        GatewayPaymentObservation observation = gateway.queryPayment(orderNo);
        OrderEvent event = eventFor(order.getStatus(), observation.status());
        TransitionResult result =
                pipeline.handle(
                        new TriggerCommand(
                                event,
                                orderNo,
                                PaymentPipeline.toDomain(observation),
                                null,
                                false,
                                false,
                                "reconciliation"));
        OrderEntity after =
                orders.findByOrderNo(orderNo)
                        .orElseThrow(() -> new OrderNotFoundException(orderNo));
        return new StatusCheckOutcome(
                orderNo, observation.status(), result, after.isNeedReconcile());
    }

    /**
     * Result of one status check.
     *
     * @param orderNo merchant order number
     * @param observation gateway observation status
     * @param result pipeline result
     * @param needReconcile reconciliation flag after the transition
     */
    public record StatusCheckOutcome(
            String orderNo,
            ObservationStatus observation,
            TransitionResult result,
            boolean needReconcile) {}

    private static OrderEvent eventFor(OrderState state, ObservationStatus observation) {
        boolean terminalPayment =
                state == OrderState.EXPIRED || state == OrderState.FORCE_CLOSED;
        if (terminalPayment && observation == ObservationStatus.CLOSED) {
            return OrderEvent.RECONCILE_CONFIRMED_UNPAID;
        }
        return OrderEvent.STATUS_CHECK;
    }
}
