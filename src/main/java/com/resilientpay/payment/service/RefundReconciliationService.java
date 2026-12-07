package com.resilientpay.payment.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.resilientpay.payment.domain.context.RefundEventPayload;
import com.resilientpay.payment.domain.order.ObservationStatus;
import com.resilientpay.payment.domain.order.OrderEvent;
import com.resilientpay.payment.domain.order.OrderState;
import com.resilientpay.payment.domain.refund.RefundStatus;
import com.resilientpay.payment.gateway.GatewayPaymentObservation;
import com.resilientpay.payment.gateway.GatewayRefundObservation;
import com.resilientpay.payment.gateway.PaymentGatewayClient;
import com.resilientpay.payment.persistence.entity.OrderEntity;
import com.resilientpay.payment.persistence.entity.RefundOrderEntity;
import com.resilientpay.payment.persistence.entity.WebhookCallbackEntity;
import com.resilientpay.payment.persistence.repository.OrderRepository;
import com.resilientpay.payment.persistence.repository.RefundOrderRepository;
import com.resilientpay.payment.persistence.repository.WebhookCallbackRepository;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Reconciles refund callbacks that arrived before the local payment/refund facts existed.
 *
 * <p>An orphan callback is stored and flagged during webhook handling. This worker queries the
 * gateway, establishes a missing payment fact when the gateway confirms it, records the external
 * refund, and moves the order to {@code REFUND_MANUAL_REQUIRED} for finance to complete. It never
 * invents a paid amount and never marks an inconsistent refund as settled.
 */
@Service
public class RefundReconciliationService {

    /** Alert code raised when an orphan refund is confirmed and handed to manual review. */
    public static final String ORPHAN_REFUND_RECONCILED = "ORPHAN_REFUND_RECONCILED";

    /** Alert code raised when gateway payment and refund facts disagree. */
    public static final String ORPHAN_REFUND_INCONSISTENT = "ORPHAN_REFUND_INCONSISTENT";

    private static final Logger log = LoggerFactory.getLogger(RefundReconciliationService.class);
    private static final String ANOMALY = "ANOMALY";
    private static final String RECONCILED = "RECONCILED";
    private static final String REFUND_EVENT_PREFIX = "REFUND_";

    private final WebhookCallbackRepository callbacks;
    private final WebhookCallbackService callbackService;
    private final OrderRepository orders;
    private final RefundOrderRepository refunds;
    private final PaymentGatewayClient gateway;
    private final PaymentPipeline pipeline;
    private final AlertSink alerts;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transactions;

    public RefundReconciliationService(
            WebhookCallbackRepository callbacks,
            WebhookCallbackService callbackService,
            OrderRepository orders,
            RefundOrderRepository refunds,
            PaymentGatewayClient gateway,
            PaymentPipeline pipeline,
            AlertSink alerts,
            ObjectMapper objectMapper,
            PlatformTransactionManager transactionManager) {
        this.callbacks = Objects.requireNonNull(callbacks, "callbacks");
        this.callbackService = Objects.requireNonNull(callbackService, "callbackService");
        this.orders = Objects.requireNonNull(orders, "orders");
        this.refunds = Objects.requireNonNull(refunds, "refunds");
        this.gateway = Objects.requireNonNull(gateway, "gateway");
        this.pipeline = Objects.requireNonNull(pipeline, "pipeline");
        this.alerts = Objects.requireNonNull(alerts, "alerts");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
        this.transactions =
                new TransactionTemplate(
                        Objects.requireNonNull(transactionManager, "transactionManager"));
        this.transactions.setPropagationBehavior(
                TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /** Reconciles every stored refund callback currently marked as anomalous. */
    public void sweep() {
        for (WebhookCallbackEntity callback : callbacks.findByProcessingOutcome(ANOMALY)) {
            if (callback.getEventType() == null
                    || !callback.getEventType().startsWith(REFUND_EVENT_PREFIX)) {
                continue;
            }
            try {
                reconcile(callback);
            } catch (RuntimeException ex) {
                log.warn("Could not reconcile callback {}", callback.getCallbackId(), ex);
            }
        }
    }

    private void reconcile(WebhookCallbackEntity callback) {
        RefundEventPayload payload = payload(callback);
        String orderNo = payload.orderNo();
        String refundId = payload.refundId();
        if (orderNo == null || orderNo.isBlank() || refundId == null || refundId.isBlank()) {
            return;
        }

        OrderEntity order = orders.findByOrderNo(orderNo).orElse(null);
        if (order == null) {
            return;
        }
        if (order.getStatus() == OrderState.PAYING) {
            order = establishPayment(order);
        }
        if (order == null
                || (order.getStatus() != OrderState.PAID
                        && order.getStatus() != OrderState.PARTIAL_REFUNDED)) {
            return;
        }
        if (refunds.findByRefundId(refundId).isPresent()) {
            callbackService.markProcessed(callback.getCallbackId(), RECONCILED);
            return;
        }

        GatewayRefundObservation observation = gateway.queryRefund(refundId);
        if (observation.status()
                        != GatewayRefundObservation.RefundObservationStatus.MATCH
                || observation.settledAmountMinor() == null) {
            return;
        }
        long settledAmountMinor = observation.settledAmountMinor();
        Long paidAmountMinor = order.getPaidAmountMinor();
        if (paidAmountMinor == null
                || settledAmountMinor <= 0
                || settledAmountMinor > paidAmountMinor) {
            alerts.raise(ORPHAN_REFUND_INCONSISTENT, detail(order, refundId));
            return;
        }

        long orderId = order.getId();
        transactions.executeWithoutResult(
                status -> {
                    RefundOrderEntity refund = new RefundOrderEntity();
                    refund.setRefundId(refundId);
                    refund.setOrder(orders.getReferenceById(orderId));
                    refund.setAmountMinor(settledAmountMinor);
                    refund.setSettledAmountMinor(settledAmountMinor);
                    refund.setRefundedQty(0);
                    refund.setStatus(RefundStatus.REFUND_SUCCESS);
                    refunds.saveAndFlush(refund);

                    TransitionResult result =
                            pipeline.handle(
                                    new TriggerCommand(
                                            OrderEvent.RECONCILE_EXTERNAL_REFUND,
                                            orderNo,
                                            null,
                                            null,
                                            false,
                                            false,
                                            "reconciliation",
                                            "ORPHAN_REFUND_CONFIRMED"));
                    result.requireAccepted();
                    if (result.status() != OrderState.REFUND_MANUAL_REQUIRED) {
                        throw new IllegalStateException(
                                "External refund did not reach manual review: "
                                        + result.status());
                    }
                });
        callbackService.markProcessed(callback.getCallbackId(), RECONCILED);
        alerts.raise(ORPHAN_REFUND_RECONCILED, detail(order, refundId));
    }

    private OrderEntity establishPayment(OrderEntity order) {
        GatewayPaymentObservation observation = gateway.queryPayment(order.getOrderNo());
        if (observation.status() != ObservationStatus.PAID
                || observation.paidAmountMinor() == null) {
            return null;
        }
        TransitionResult result =
                pipeline.handle(
                        new TriggerCommand(
                                OrderEvent.STATUS_CHECK,
                                order.getOrderNo(),
                                PaymentPipeline.toDomain(observation),
                                null,
                                false,
                                false,
                                "reconciliation"));
        if (result.status() != OrderState.PAID) {
            return null;
        }
        return orders.findByOrderNo(order.getOrderNo()).orElse(null);
    }

    private RefundEventPayload payload(WebhookCallbackEntity callback) {
        try {
            return objectMapper.readValue(callback.getRawPayload(), RefundEventPayload.class);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException(
                    "Stored refund callback is not valid JSON: " + callback.getCallbackId(), ex);
        }
    }

    private static Map<String, Object> detail(OrderEntity order, String refundId) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("orderNo", order.getOrderNo());
        detail.put("refundId", refundId);
        detail.put("status", order.getStatus().name());
        return detail;
    }
}
