package com.resilientpay.payment.web;

import com.resilientpay.payment.config.GatewayProperties;
import com.resilientpay.payment.domain.context.PaymentEventPayload;
import com.resilientpay.payment.domain.context.RefundEventPayload;
import com.resilientpay.payment.domain.order.OrderEvent;
import com.resilientpay.payment.fsm.TransitionKind;
import com.resilientpay.payment.fsm.TransitionOutcome;
import com.resilientpay.payment.service.OrderNotFoundException;
import com.resilientpay.payment.service.PaymentService;
import com.resilientpay.payment.service.RefundService;
import com.resilientpay.payment.service.TransitionResult;
import com.resilientpay.payment.service.WebhookCallbackService;
import com.resilientpay.payment.webhook.WebhookAdapter;
import com.resilientpay.payment.webhook.WebhookAdapterRegistry;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Objects;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Channel-routed signed payment and refund callback endpoints.
 *
 * <p>The raw body is verified by the channel's {@link WebhookAdapter} before JSON parsing. Every
 * validly signed callback is persisted before dispatch, and every such request returns 200,
 * including duplicates, unknown orders, and contradictory pairs. Verification failures reach the
 * global handler as 401.
 */
@RestController
@RequestMapping("/api/v1/webhooks")
public class WebhookController {

    private static final String OUTCOME_DUPLICATE = "DUPLICATE";
    private static final String OUTCOME_PROCESSED = "PROCESSED";
    private static final String OUTCOME_UNKNOWN_ORDER = "UNKNOWN_ORDER";
    private static final String OUTCOME_DEFERRED = "DEFERRED";
    private static final String OUTCOME_ANOMALY = "ANOMALY";

    private final WebhookAdapterRegistry adapters;
    private final WebhookCallbackService callbacks;
    private final PaymentService payments;
    private final RefundService refunds;
    private final GatewayProperties gatewayProperties;

    public WebhookController(
            WebhookAdapterRegistry adapters,
            WebhookCallbackService callbacks,
            PaymentService payments,
            RefundService refunds,
            GatewayProperties gatewayProperties) {
        this.adapters = Objects.requireNonNull(adapters, "adapters");
        this.callbacks = Objects.requireNonNull(callbacks, "callbacks");
        this.payments = Objects.requireNonNull(payments, "payments");
        this.refunds = Objects.requireNonNull(refunds, "refunds");
        this.gatewayProperties = Objects.requireNonNull(gatewayProperties, "gatewayProperties");
    }

    @PostMapping("/pay")
    public ResponseEntity<Map<String, Object>> pay(
            @RequestBody byte[] rawBody, @RequestHeader Map<String, String> headers) {
        return handlePay(gatewayProperties.getDefaultChannel(), rawBody, headers);
    }

    @PostMapping("/{channel}/pay")
    public ResponseEntity<Map<String, Object>> payForChannel(
            @PathVariable String channel,
            @RequestBody byte[] rawBody,
            @RequestHeader Map<String, String> headers) {
        return handlePay(channel, rawBody, headers);
    }

    @PostMapping("/refund")
    public ResponseEntity<Map<String, Object>> refund(
            @RequestBody byte[] rawBody, @RequestHeader Map<String, String> headers) {
        return handleRefund(gatewayProperties.getDefaultChannel(), rawBody, headers);
    }

    @PostMapping("/{channel}/refund")
    public ResponseEntity<Map<String, Object>> refundForChannel(
            @PathVariable String channel,
            @RequestBody byte[] rawBody,
            @RequestHeader Map<String, String> headers) {
        return handleRefund(channel, rawBody, headers);
    }

    private ResponseEntity<Map<String, Object>> handlePay(
            String channel, byte[] rawBody, Map<String, String> headers) {
        WebhookAdapter adapter = adapters.require(channel);
        adapter.verify(headers, rawBody);
        PaymentEventPayload payload = adapter.parsePayment(rawBody);
        if (payload.eventId() == null || payload.eventId().isBlank()) {
            throw new IllegalArgumentException("eventId must not be blank");
        }
        if (payload.eventType() != OrderEvent.PAY_SUCCESS
                && payload.eventType() != OrderEvent.PAY_FAILED) {
            throw new IllegalArgumentException("Unsupported payment event: " + payload.eventType());
        }
        callbacks.store(
                payload.eventId(),
                payload.eventType().name(),
                new String(rawBody, StandardCharsets.UTF_8));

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
            // The callback is durable and can be replayed; the gateway must not keep retrying.
            outcome = OUTCOME_DEFERRED;
        }
        callbacks.markProcessed(payload.eventId(), outcome);
        return accepted(result);
    }

    private ResponseEntity<Map<String, Object>> handleRefund(
            String channel, byte[] rawBody, Map<String, String> headers) {
        WebhookAdapter adapter = adapters.require(channel);
        adapter.verify(headers, rawBody);
        RefundEventPayload payload = adapter.parseRefund(rawBody);
        if (payload.eventId() == null || payload.eventId().isBlank()) {
            throw new IllegalArgumentException("eventId must not be blank");
        }
        if (payload.eventType() != OrderEvent.REFUND_CALLBACK_SUCCESS
                && payload.eventType() != OrderEvent.REFUND_CALLBACK_FAILED) {
            throw new IllegalArgumentException("Unsupported refund event: " + payload.eventType());
        }
        callbacks.store(
                payload.eventId(),
                payload.eventType().name(),
                new String(rawBody, StandardCharsets.UTF_8));

        TransitionResult result = null;
        String outcome;
        try {
            result = refunds.onRefundCallback(payload);
            outcome = outcome(result);
        } catch (OrderNotFoundException ex) {
            outcome = OUTCOME_UNKNOWN_ORDER;
        } catch (RuntimeException ex) {
            outcome = OUTCOME_DEFERRED;
        }
        callbacks.markProcessed(payload.eventId(), outcome);
        return accepted(result);
    }

    private static String outcome(TransitionResult result) {
        if (result.decision().outcome() == TransitionOutcome.REJECT
                || result.decision().kind() == TransitionKind.ANOMALY_ALERT) {
            return OUTCOME_ANOMALY;
        }
        return result.duplicate() ? OUTCOME_DUPLICATE : OUTCOME_PROCESSED;
    }

    private static ResponseEntity<Map<String, Object>> accepted(TransitionResult result) {
        boolean duplicate = result != null && result.duplicate();
        return ResponseEntity.status(HttpStatus.OK)
                .body(Map.of("received", true, "duplicate", duplicate));
    }
}
