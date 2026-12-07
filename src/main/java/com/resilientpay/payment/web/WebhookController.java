package com.resilientpay.payment.web;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.resilientpay.payment.domain.context.PaymentEventPayload;
import com.resilientpay.payment.domain.context.RefundEventPayload;
import com.resilientpay.payment.domain.order.OrderEvent;
import com.resilientpay.payment.fsm.TransitionKind;
import com.resilientpay.payment.fsm.TransitionOutcome;
import com.resilientpay.payment.security.WebhookHeaders;
import com.resilientpay.payment.security.WebhookVerificationService;
import com.resilientpay.payment.service.OrderNotFoundException;
import com.resilientpay.payment.service.PaymentService;
import com.resilientpay.payment.service.RefundService;
import com.resilientpay.payment.service.TransitionResult;
import com.resilientpay.payment.service.WebhookCallbackService;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Objects;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Signed payment and refund callback endpoints.
 *
 * <p>The raw body is verified before JSON parsing. Every validly signed callback is persisted
 * before dispatch, and every such request returns 200, including duplicates, unknown orders, and
 * contradictory pairs. Verification failures reach the global handler as 401.
 */
@RestController
@RequestMapping("/api/v1/webhooks")
public class WebhookController {

    private static final String OUTCOME_DUPLICATE = "DUPLICATE";
    private static final String OUTCOME_PROCESSED = "PROCESSED";
    private static final String OUTCOME_UNKNOWN_ORDER = "UNKNOWN_ORDER";
    private static final String OUTCOME_DEFERRED = "DEFERRED";
    private static final String OUTCOME_ANOMALY = "ANOMALY";

    private final WebhookVerificationService verification;
    private final WebhookCallbackService callbacks;
    private final PaymentService payments;
    private final RefundService refunds;
    private final ObjectMapper objectMapper;

    public WebhookController(
            WebhookVerificationService verification,
            WebhookCallbackService callbacks,
            PaymentService payments,
            RefundService refunds,
            ObjectMapper objectMapper) {
        this.verification = Objects.requireNonNull(verification, "verification");
        this.callbacks = Objects.requireNonNull(callbacks, "callbacks");
        this.payments = Objects.requireNonNull(payments, "payments");
        this.refunds = Objects.requireNonNull(refunds, "refunds");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
    }

    @PostMapping("/pay")
    public ResponseEntity<Map<String, Object>> pay(
            @RequestBody byte[] rawBody,
            @RequestHeader("X-Signature") String signature,
            @RequestHeader("X-Signature-Algorithm") String algorithm,
            @RequestHeader("X-Timestamp") String timestamp,
            @RequestHeader("X-Nonce") String nonce,
            @RequestHeader(value = "X-Key-Id", required = false) String keyId) {
        verification.verify(headers(signature, algorithm, timestamp, nonce, keyId), rawBody);
        PaymentEventPayload payload = parse(rawBody, PaymentEventPayload.class);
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

    @PostMapping("/refund")
    public ResponseEntity<Map<String, Object>> refund(
            @RequestBody byte[] rawBody,
            @RequestHeader("X-Signature") String signature,
            @RequestHeader("X-Signature-Algorithm") String algorithm,
            @RequestHeader("X-Timestamp") String timestamp,
            @RequestHeader("X-Nonce") String nonce,
            @RequestHeader(value = "X-Key-Id", required = false) String keyId) {
        verification.verify(headers(signature, algorithm, timestamp, nonce, keyId), rawBody);
        RefundEventPayload payload = parse(rawBody, RefundEventPayload.class);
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

    private static WebhookHeaders headers(
            String signature,
            String algorithm,
            String timestamp,
            String nonce,
            String keyId) {
        return new WebhookHeaders(
                signature,
                algorithm,
                timestamp,
                nonce,
                keyId == null ? "" : keyId);
    }

    private <T> T parse(byte[] rawBody, Class<T> type) {
        try {
            return objectMapper.readValue(rawBody, type);
        } catch (IOException ex) {
            throw new MalformedJsonException("Malformed JSON body", ex);
        }
    }

    private static ResponseEntity<Map<String, Object>> accepted(TransitionResult result) {
        boolean duplicate = result != null && result.duplicate();
        return ResponseEntity.status(HttpStatus.OK)
                .body(Map.of("received", true, "duplicate", duplicate));
    }
}
