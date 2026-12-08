package com.resilientpay.payment.config;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Security-related configuration.
 *
 * <p>Binds the {@code security.*} keys introduced with the application defaults. The webhook
 * secret is supplied by the {@code WEBHOOK_SECRET} environment variable in production and as
 * {@code dev-secret} by the demo profile; no production secret is committed. The algorithm
 * whitelist is configuration-driven so the verifier never trusts a {@code sign_type} field from a
 * payload.
 */
@Component
@ConfigurationProperties(prefix = "security")
public class SecurityProperties {

    /** Shared secret used by the HMAC-SHA256 verifier. */
    private String webhookSecret = "";

    /** RSA public key used by the RSA2 verifier, as PEM or base64-encoded X.509 DER. */
    private String webhookRsaPublicKey = "";

    /** Algorithms accepted for webhook verification. */
    private List<String> webhookAlgorithms = new ArrayList<>(List.of("HMAC_SHA256"));

    /**
     * Short-lived manager override token for force-close and forced refunds.
     *
     * <p>Blank disables token-based override; a manager principal is still accepted. The demo
     * profile supplies a deterministic value; production reads {@code MANAGER_TOKEN}.
     */
    private String managerToken = "";

    /** HMAC secret used to sign and verify POS and operations bearer tokens. */
    private String tokenSecret = "";

    /** Token required by internal service endpoints. Blank denies every internal call. */
    private String internalToken = "";

    /** Maximum requests allowed per credential inside one rate-limit window. */
    private int rateLimitRequests = 120;

    /** Length of the per-credential rate-limit window. */
    private Duration rateLimitWindow = Duration.ofMinutes(1);

    public String getWebhookSecret() {
        return webhookSecret;
    }

    public void setWebhookSecret(String webhookSecret) {
        this.webhookSecret = Objects.requireNonNull(webhookSecret, "webhookSecret must not be null");
    }

    public String getWebhookRsaPublicKey() {
        return webhookRsaPublicKey;
    }

    public void setWebhookRsaPublicKey(String webhookRsaPublicKey) {
        this.webhookRsaPublicKey =
                Objects.requireNonNull(webhookRsaPublicKey, "webhookRsaPublicKey must not be null");
    }

    public List<String> getWebhookAlgorithms() {
        return List.copyOf(webhookAlgorithms);
    }

    public void setWebhookAlgorithms(List<String> webhookAlgorithms) {
        this.webhookAlgorithms =
                new ArrayList<>(
                        Objects.requireNonNull(webhookAlgorithms, "webhookAlgorithms must not be null"));
    }

    public String getManagerToken() {
        return managerToken;
    }

    public void setManagerToken(String managerToken) {
        this.managerToken = Objects.requireNonNull(managerToken, "managerToken must not be null");
    }

    public String getTokenSecret() {
        return tokenSecret;
    }

    public void setTokenSecret(String tokenSecret) {
        this.tokenSecret = Objects.requireNonNull(tokenSecret, "tokenSecret must not be null");
    }

    public String getInternalToken() {
        return internalToken;
    }

    public void setInternalToken(String internalToken) {
        this.internalToken = Objects.requireNonNull(internalToken, "internalToken must not be null");
    }

    public int getRateLimitRequests() {
        return rateLimitRequests;
    }

    public void setRateLimitRequests(int rateLimitRequests) {
        this.rateLimitRequests = rateLimitRequests;
    }

    public Duration getRateLimitWindow() {
        return rateLimitWindow;
    }

    public void setRateLimitWindow(Duration rateLimitWindow) {
        this.rateLimitWindow =
                Objects.requireNonNull(rateLimitWindow, "rateLimitWindow must not be null");
    }
}
