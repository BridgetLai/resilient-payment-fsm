package com.resilientpay.payment.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.resilientpay.payment.domain.context.PaymentEventPayload;
import com.resilientpay.payment.domain.context.RefundEventPayload;
import com.resilientpay.payment.domain.order.OrderEvent;
import com.resilientpay.payment.persistence.entity.WebhookCallbackEntity;
import com.resilientpay.payment.service.InventoryShortfallQueryService;
import com.resilientpay.payment.service.InventoryShortfallQueryService.ShortfallPage;
import com.resilientpay.payment.service.PaymentService;
import com.resilientpay.payment.service.ReconciliationService;
import com.resilientpay.payment.service.ReconciliationService.StatusCheckOutcome;
import com.resilientpay.payment.service.RefundService;
import com.resilientpay.payment.service.TransitionResult;
import com.resilientpay.payment.service.WebhookCallbackService;
import java.io.IOException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Internal operations endpoints: status check, callback replay, and shortfall queries. */
@RestController
@RequestMapping("/api/v1/internal")
public class InternalController {

    private final ReconciliationService reconciliation;
    private final WebhookCallbackService callbacks;
    private final PaymentService payments;
    private final RefundService refunds;
    private final InventoryShortfallQueryService shortfalls;
    private final ObjectMapper objectMapper;

    public InternalController(
            ReconciliationService reconciliation,
            WebhookCallbackService callbacks,
            PaymentService payments,
            RefundService refunds,
            InventoryShortfallQueryService shortfalls,
            ObjectMapper objectMapper) {
        this.reconciliation = Objects.requireNonNull(reconciliation, "reconciliation");
        this.callbacks = Objects.requireNonNull(callbacks, "callbacks");
        this.payments = Objects.requireNonNull(payments, "payments");
        this.refunds = Objects.requireNonNull(refunds, "refunds");
        this.shortfalls = Objects.requireNonNull(shortfalls, "shortfalls");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
    }

    @PostMapping("/orders/{orderNo}/status-check")
    public Map<String, Object> statusCheck(@PathVariable String orderNo) {
        StatusCheckOutcome outcome = reconciliation.statusCheckWithObservation(orderNo);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("orderNo", outcome.orderNo());
        response.put("observation", outcome.observation().name());
        response.put("resultingStatus", outcome.result().status().name());
        response.put("needReconcile", outcome.needReconcile());
        return response;
    }

    @PostMapping("/webhooks/{callbackId}/replay")
    public Map<String, Object> replay(@PathVariable String callbackId) {
        WebhookCallbackEntity row = callbacks.require(callbackId);
        TransitionResult result = replay(row);
        callbacks.markReplayed(callbackId, "REPLAYED");
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("callbackId", callbackId);
        response.put("eventType", row.getEventType());
        response.put("resultingStatus", result.status().name());
        response.put("duplicate", result.duplicate());
        return response;
    }

    @GetMapping("/inventory/shortfalls")
    public ShortfallPage shortfalls(
            @RequestParam String storeId,
            @RequestParam(required = false) String status,
            @RequestParam(required = false)
                    @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME)
                    Instant from,
            @RequestParam(required = false)
                    @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME)
                    Instant to,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "50") int size) {
        return shortfalls.query(storeId, status, from, to, page, size);
    }

    private TransitionResult replay(WebhookCallbackEntity row) {
        try {
            if (row.getEventType().startsWith("PAY_")) {
                PaymentEventPayload payload =
                        objectMapper.readValue(row.getRawPayload(), PaymentEventPayload.class);
                return payload.eventType() == OrderEvent.PAY_SUCCESS
                        ? payments.onPaySuccess(payload)
                        : payments.onPayFailed(payload);
            }
            if (row.getEventType().startsWith("REFUND_")) {
                RefundEventPayload payload =
                        objectMapper.readValue(row.getRawPayload(), RefundEventPayload.class);
                return refunds.onRefundCallback(payload);
            }
        } catch (IOException ex) {
            throw new MalformedJsonException("Stored callback payload is not valid JSON", ex);
        }
        throw new IllegalArgumentException("Unsupported callback type: " + row.getEventType());
    }
}
