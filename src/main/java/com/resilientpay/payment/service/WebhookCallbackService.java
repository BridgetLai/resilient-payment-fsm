package com.resilientpay.payment.service;

import com.resilientpay.payment.persistence.entity.WebhookCallbackEntity;
import com.resilientpay.payment.persistence.repository.WebhookCallbackRepository;
import java.util.Objects;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Persists every validly signed webhook before dispatch.
 *
 * <p>Each write uses its own transaction so a callback survives a business rollback. The stored
 * raw payload is the replay source of truth.
 */
@Service
public class WebhookCallbackService {

    /** Source value for gateway callbacks. */
    public static final String SOURCE_GATEWAY = "GATEWAY";

    /** Verification result for a callback whose signature passed. */
    public static final String VERIFIED = "VERIFIED";

    private final WebhookCallbackRepository callbacks;
    private final TransactionTemplate transactions;

    public WebhookCallbackService(
            WebhookCallbackRepository callbacks,
            PlatformTransactionManager transactionManager) {
        this.callbacks = Objects.requireNonNull(callbacks, "callbacks");
        this.transactions =
                new TransactionTemplate(
                        Objects.requireNonNull(transactionManager, "transactionManager"));
        this.transactions.setPropagationBehavior(
                TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /**
     * Stores a verified callback, returning the existing row for a repeated event id.
     *
     * @param callbackId gateway event identifier
     * @param eventType callback event name
     * @param rawPayload raw request body
     * @return persisted callback row
     */
    public WebhookCallbackEntity store(String callbackId, String eventType, String rawPayload) {
        requireText(callbackId, "callbackId");
        requireText(eventType, "eventType");
        return transactions.execute(
                status -> {
                    WebhookCallbackEntity row =
                            callbacks
                                    .findByCallbackId(callbackId)
                                    .orElseGet(
                                            () -> {
                                                WebhookCallbackEntity fresh =
                                                        new WebhookCallbackEntity();
                                                fresh.setCallbackId(callbackId);
                                                fresh.setSource(SOURCE_GATEWAY);
                                                fresh.setVerificationResult(VERIFIED);
                                                fresh.setReplayMarker(false);
                                                return fresh;
                                            });
                    row.setEventType(eventType);
                    row.setRawPayload(rawPayload);
                    return callbacks.saveAndFlush(row);
                });
    }

    /**
     * Records the outcome of a first delivery.
     *
     * @param callbackId gateway event identifier
     * @param outcome processing outcome
     */
    public void markProcessed(String callbackId, String outcome) {
        update(callbackId, outcome, false);
    }

    /**
     * Records the outcome of a replay and marks the row as replayed.
     *
     * @param callbackId gateway event identifier
     * @param outcome processing outcome
     */
    public void markReplayed(String callbackId, String outcome) {
        update(callbackId, outcome, true);
    }

    /**
     * Loads one stored callback.
     *
     * @param callbackId gateway event identifier
     * @return stored callback
     * @throws IllegalArgumentException when the callback is unknown
     */
    public WebhookCallbackEntity require(String callbackId) {
        return callbacks
                .findByCallbackId(callbackId)
                .orElseThrow(
                        () -> new IllegalArgumentException("Unknown callback: " + callbackId));
    }

    private void update(String callbackId, String outcome, boolean replay) {
        transactions.executeWithoutResult(
                status ->
                        callbacks
                                .findByCallbackId(callbackId)
                                .ifPresent(
                                        row -> {
                                            row.setProcessingOutcome(outcome);
                                            if (replay) {
                                                row.setReplayMarker(true);
                                            }
                                            callbacks.saveAndFlush(row);
                                        }));
    }

    private static void requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " must not be blank");
        }
    }
}
