package com.resilientpay.payment.persistence.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;
import org.hibernate.annotations.CreationTimestamp;

/**
 * Persistence representation of a received webhook callback.
 *
 * <p>Rows for unknown or mismatched callbacks are retained for replay, with
 * {@code replay_marker} recording whether the callback was replayed.
 */
@Entity
@Table(name = "t_webhook_callback")
public class WebhookCallbackEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "callback_id", nullable = false, unique = true, length = 128)
    private String callbackId;

    @Column(name = "source", nullable = false, length = 32)
    private String source;

    @Column(name = "event_type", nullable = false, length = 64)
    private String eventType;

    @Column(name = "verification_result", nullable = false, length = 32)
    private String verificationResult;

    @Column(name = "processing_outcome", length = 64)
    private String processingOutcome;

    @Column(name = "raw_payload", nullable = false, columnDefinition = "json")
    private String rawPayload;

    @Column(name = "replay_marker", nullable = false)
    private boolean replayMarker;

    @Version
    @Column(name = "version", nullable = false)
    private long version;

    @CreationTimestamp
    @Column(name = "received_at", nullable = false, updatable = false)
    private Instant receivedAt;

    public WebhookCallbackEntity() {}

    public Long getId() {
        return id;
    }

    public String getCallbackId() {
        return callbackId;
    }

    public void setCallbackId(String callbackId) {
        this.callbackId = callbackId;
    }

    public String getSource() {
        return source;
    }

    public void setSource(String source) {
        this.source = source;
    }

    public String getEventType() {
        return eventType;
    }

    public void setEventType(String eventType) {
        this.eventType = eventType;
    }

    public String getVerificationResult() {
        return verificationResult;
    }

    public void setVerificationResult(String verificationResult) {
        this.verificationResult = verificationResult;
    }

    public String getProcessingOutcome() {
        return processingOutcome;
    }

    public void setProcessingOutcome(String processingOutcome) {
        this.processingOutcome = processingOutcome;
    }

    public String getRawPayload() {
        return rawPayload;
    }

    public void setRawPayload(String rawPayload) {
        this.rawPayload = rawPayload;
    }

    public boolean isReplayMarker() {
        return replayMarker;
    }

    public void setReplayMarker(boolean replayMarker) {
        this.replayMarker = replayMarker;
    }

    public long getVersion() {
        return version;
    }

    public Instant getReceivedAt() {
        return receivedAt;
    }
}
