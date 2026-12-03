package com.resilientpay.payment.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.resilientpay.payment.domain.context.PaymentEventPayload;
import com.resilientpay.payment.domain.order.OrderEvent;
import com.resilientpay.payment.fsm.TransitionDecision;
import com.resilientpay.payment.persistence.entity.OrderEntity;
import com.resilientpay.payment.persistence.entity.WebhookCallbackEntity;
import com.resilientpay.payment.persistence.repository.OrderRepository;
import com.resilientpay.payment.persistence.repository.WebhookCallbackRepository;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Applies verified payment callbacks through the FSM pipeline.
 *
 * <p>Every callback is correlated by {@code (merchant, orderNo, channelTxId)} before the FSM sees
 * it. A same-transaction duplicate is absorbed by the pipeline's idempotent rows. A mismatched
 * transaction id is an invariant violation, not a business event: the callback is retained for
 * replay, a P1 alert is raised, and the order is left unchanged. A definitive {@code PAY_FAILED}
 * releases inventory and enqueues the system cleanup close; a late {@code PAY_SUCCESS} on a
 * terminal order moves it to {@code ABNORMAL_REFUNDING} and the pipeline creates the order-level
 * refund for the actual paid amount.
 */
@Service
public class PaymentService {

    private static final Logger log = LoggerFactory.getLogger(PaymentService.class);

    private static final String SOURCE_GATEWAY = "GATEWAY";
    private static final String VERIFICATION_VERIFIED = "VERIFIED";
    private static final String OUTCOME_INVARIANT = AlertSink.INVARIANT_TXID_MISMATCH;
    private static final String REASON_TXID_MISMATCH = "CALLBACK_TXID_MISMATCH";
    private static final int LOCK_RETRY_ATTEMPTS = 5;
    private static final long LOCK_RETRY_SLEEP_MILLIS = 25L;

    private final PaymentPipeline pipeline;
    private final CallbackCorrelationService correlation;
    private final OrderRepository orders;
    private final WebhookCallbackRepository callbacks;
    private final AlertSink alerts;
    private final ObjectMapper objectMapper;

    public PaymentService(
            PaymentPipeline pipeline,
            CallbackCorrelationService correlation,
            OrderRepository orders,
            WebhookCallbackRepository callbacks,
            AlertSink alerts,
            ObjectMapper objectMapper) {
        this.pipeline = Objects.requireNonNull(pipeline, "pipeline");
        this.correlation = Objects.requireNonNull(correlation, "correlation");
        this.orders = Objects.requireNonNull(orders, "orders");
        this.callbacks = Objects.requireNonNull(callbacks, "callbacks");
        this.alerts = Objects.requireNonNull(alerts, "alerts");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
    }

    /**
     * Handles a verified {@code PAY_SUCCESS} callback.
     *
     * @param payload verified callback payload
     * @return resulting order state and whether the callback repeated a recorded success
     * @throws OrderNotFoundException when the order is unknown
     */
    public TransitionResult onPaySuccess(PaymentEventPayload payload) {
        return handle(payload, OrderEvent.PAY_SUCCESS);
    }

    /**
     * Handles a verified {@code PAY_FAILED} callback.
     *
     * @param payload verified callback payload
     * @return resulting order state and whether the callback repeated a recorded failure
     * @throws OrderNotFoundException when the order is unknown
     */
    public TransitionResult onPayFailed(PaymentEventPayload payload) {
        return handle(payload, OrderEvent.PAY_FAILED);
    }

    private TransitionResult handle(PaymentEventPayload payload, OrderEvent expectedEvent) {
        Objects.requireNonNull(payload, "payload");
        if (payload.eventType() != null && payload.eventType() != expectedEvent) {
            throw new IllegalArgumentException(
                    "Callback event "
                            + payload.eventType()
                            + " cannot be handled as "
                            + expectedEvent);
        }

        CallbackCorrelationService.CorrelationResult result =
                correlation.correlate(
                        payload.orderNo(), payload.channelTxId(), payload.merchantId());
        if (result == CallbackCorrelationService.CorrelationResult.UNKNOWN_ORDER) {
            storeCallback(payload, expectedEvent, AlertSink.UNKNOWN_ORDER);
            alerts.raise(AlertSink.UNKNOWN_ORDER, detail(payload));
            throw new OrderNotFoundException(payload.orderNo());
        }
        if (result == CallbackCorrelationService.CorrelationResult.MISMATCH) {
            storeCallback(payload, expectedEvent, OUTCOME_INVARIANT);
            alerts.raise(AlertSink.INVARIANT_TXID_MISMATCH, detail(payload));
            OrderEntity order =
                    orders.findByOrderNo(payload.orderNo())
                            .orElseThrow(() -> new OrderNotFoundException(payload.orderNo()));
            return TransitionResult.of(
                    order.getStatus(),
                    TransitionDecision.reject(order.getStatus(), REASON_TXID_MISMATCH));
        }

        return dispatch(expectedEvent, payload);
    }

    private TransitionResult dispatch(OrderEvent event, PaymentEventPayload payload) {
        PaymentPipeline.RetryablePipelineException last = null;
        for (int attempt = 0; attempt < LOCK_RETRY_ATTEMPTS; attempt++) {
            try {
                return pipeline.handle(
                        new TriggerCommand(event, payload.orderNo(), null, payload, false, false,
                                "webhook"));
            } catch (PaymentPipeline.RetryablePipelineException contention) {
                // Duplicate callbacks arrive in bursts. A short bounded retry absorbs transient
                // order-lock contention instead of surfacing a 5xx that makes the gateway retry.
                last = contention;
                if (attempt + 1 < LOCK_RETRY_ATTEMPTS) {
                    try {
                        Thread.sleep(LOCK_RETRY_SLEEP_MILLIS);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw contention;
                    }
                }
            }
        }
        throw Objects.requireNonNull(last, "retryable failure");
    }

    private void storeCallback(
            PaymentEventPayload payload, OrderEvent event, String processingOutcome) {
        try {
            if (payload.eventId() == null || payload.eventId().isBlank()) {
                return;
            }
            WebhookCallbackEntity row =
                    callbacks
                            .findByCallbackId(payload.eventId())
                            .orElseGet(
                                    () -> {
                                        WebhookCallbackEntity fresh = new WebhookCallbackEntity();
                                        fresh.setCallbackId(payload.eventId());
                                        fresh.setSource(SOURCE_GATEWAY);
                                        fresh.setEventType(event.name());
                                        fresh.setVerificationResult(VERIFICATION_VERIFIED);
                                        fresh.setRawPayload(toJson(payload));
                                        fresh.setReplayMarker(false);
                                        return fresh;
                                    });
            row.setProcessingOutcome(processingOutcome);
            callbacks.save(row);
        } catch (RuntimeException ex) {
            // Persisting the callback is diagnostic; it must not mask the invariant rejection.
            log.error(
                    "Could not persist callback {} for order {}",
                    payload.eventId(),
                    payload.orderNo(),
                    ex);
        }
    }

    private static Map<String, Object> detail(PaymentEventPayload payload) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("eventId", payload.eventId());
        detail.put("eventType", payload.eventType() == null ? null : payload.eventType().name());
        detail.put("merchantId", payload.merchantId());
        detail.put("orderNo", payload.orderNo());
        detail.put("channelTxId", payload.channelTxId());
        return detail;
    }

    private String toJson(PaymentEventPayload payload) {
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Could not serialize callback payload", ex);
        }
    }
}
