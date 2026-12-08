package com.resilientpay.payment.config;

import com.resilientpay.payment.gateway.GatewayMode;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Gateway-related configuration.
 *
 * <p>Binds the {@code gateway.*} keys. The query timeout bounds every status observation taken
 * outside an order lock, so a slow provider can never extend the sub-20ms lock hold. The merchant
 * id and currency identify the fake adapter's default attribution in local demos.
 */
@Component
@ConfigurationProperties(prefix = "gateway")
public class GatewayProperties {

    /** Timeout applied to a gateway status observation; defaults to three seconds. */
    private Duration queryTimeout = Duration.ofSeconds(3);

    /** Maximum time a caller waits for one gateway call on a channel; defaults to three seconds. */
    private Duration callTimeout = Duration.ofSeconds(3);

    /** Worker threads used for synchronous gateway calls on one channel. */
    private int requestThreads = 4;

    /** Queued synchronous calls tolerated per channel before new calls are rejected. */
    private int requestQueue = 16;

    /** Worker threads used for background outbox delivery on one channel. */
    private int outboxThreads = 1;

    /** Queued outbox groups tolerated per channel before the channel is skipped for one sweep. */
    private int outboxQueue = 32;

    /** Merchant id attributed by the fake gateway. */
    private String merchantId = "M001";

    /** ISO 4217 currency reported by the fake gateway. */
    private String currency = "CNY";

    /** Initial availability mode of the fake gateway. */
    private GatewayMode mode = GatewayMode.UP;

    /** Channel used when an order does not name one. */
    private String defaultChannel = "default";

    /** Per-channel overrides keyed by channel code. */
    private Map<String, ChannelConfig> channels = new LinkedHashMap<>();

    /**
     * Resolves the effective configuration for a channel, applying the top-level defaults to any
     * field the channel does not override.
     *
     * @param channel channel code, for example {@code jdpay}
     * @return effective channel configuration
     */
    public ChannelConfig channel(String channel) {
        ChannelConfig configured = channels.get(channel);
        ChannelConfig resolved = new ChannelConfig();
        resolved.setMerchantId(
                configured != null && configured.getMerchantId() != null
                        ? configured.getMerchantId()
                        : merchantId);
        resolved.setCurrency(
                configured != null && configured.getCurrency() != null
                        ? configured.getCurrency()
                        : currency);
        resolved.setMode(
                configured != null && configured.getMode() != null
                        ? configured.getMode()
                        : mode);
        resolved.setQueryTimeout(
                configured != null && configured.getQueryTimeout() != null
                        ? configured.getQueryTimeout()
                        : queryTimeout);
        resolved.setCallTimeout(
                configured != null && configured.getCallTimeout() != null
                        ? configured.getCallTimeout()
                        : callTimeout);
        resolved.setRequestThreads(
                configured != null && configured.getRequestThreads() != null
                        ? configured.getRequestThreads()
                        : requestThreads);
        resolved.setRequestQueue(
                configured != null && configured.getRequestQueue() != null
                        ? configured.getRequestQueue()
                        : requestQueue);
        resolved.setOutboxThreads(
                configured != null && configured.getOutboxThreads() != null
                        ? configured.getOutboxThreads()
                        : outboxThreads);
        resolved.setOutboxQueue(
                configured != null && configured.getOutboxQueue() != null
                        ? configured.getOutboxQueue()
                        : outboxQueue);
        return resolved;
    }

    public Duration getQueryTimeout() {
        return queryTimeout;
    }

    public void setQueryTimeout(Duration queryTimeout) {
        this.queryTimeout = requirePositive(queryTimeout, "queryTimeout");
    }

    public Duration getCallTimeout() {
        return callTimeout;
    }

    public void setCallTimeout(Duration callTimeout) {
        this.callTimeout = requirePositive(callTimeout, "callTimeout");
    }

    public int getRequestThreads() {
        return requestThreads;
    }

    public void setRequestThreads(int requestThreads) {
        this.requestThreads = requirePositive(requestThreads, "requestThreads");
    }

    public int getRequestQueue() {
        return requestQueue;
    }

    public void setRequestQueue(int requestQueue) {
        this.requestQueue = requireNonNegative(requestQueue, "requestQueue");
    }

    public int getOutboxThreads() {
        return outboxThreads;
    }

    public void setOutboxThreads(int outboxThreads) {
        this.outboxThreads = requirePositive(outboxThreads, "outboxThreads");
    }

    public int getOutboxQueue() {
        return outboxQueue;
    }

    public void setOutboxQueue(int outboxQueue) {
        this.outboxQueue = requireNonNegative(outboxQueue, "outboxQueue");
    }

    public String getMerchantId() {
        return merchantId;
    }

    public void setMerchantId(String merchantId) {
        if (merchantId == null || merchantId.isBlank()) {
            throw new IllegalArgumentException("merchantId must not be blank");
        }
        this.merchantId = merchantId;
    }

    public String getCurrency() {
        return currency;
    }

    public void setCurrency(String currency) {
        if (currency == null || currency.isBlank()) {
            throw new IllegalArgumentException("currency must not be blank");
        }
        this.currency = currency;
    }

    public GatewayMode getMode() {
        return mode;
    }

    public void setMode(GatewayMode mode) {
        this.mode = Objects.requireNonNull(mode, "mode must not be null");
    }

    public String getDefaultChannel() {
        return defaultChannel;
    }

    public void setDefaultChannel(String defaultChannel) {
        if (defaultChannel == null || defaultChannel.isBlank()) {
            throw new IllegalArgumentException("defaultChannel must not be blank");
        }
        this.defaultChannel = defaultChannel;
    }

    public Map<String, ChannelConfig> getChannels() {
        return Map.copyOf(channels);
    }

    public void setChannels(Map<String, ChannelConfig> channels) {
        this.channels = channels == null ? new LinkedHashMap<>() : new LinkedHashMap<>(channels);
    }

    /** Per-channel gateway configuration; unset fields fall back to the top-level defaults. */
    public static class ChannelConfig {

        private String merchantId;
        private String currency;
        private GatewayMode mode;
        private Duration queryTimeout;
        private Duration callTimeout;
        private Integer requestThreads;
        private Integer requestQueue;
        private Integer outboxThreads;
        private Integer outboxQueue;

        public String getMerchantId() {
            return merchantId;
        }

        public void setMerchantId(String merchantId) {
            if (merchantId == null || merchantId.isBlank()) {
                throw new IllegalArgumentException("merchantId must not be blank");
            }
            this.merchantId = merchantId;
        }

        public String getCurrency() {
            return currency;
        }

        public void setCurrency(String currency) {
            if (currency == null || currency.isBlank()) {
                throw new IllegalArgumentException("currency must not be blank");
            }
            this.currency = currency;
        }

        public GatewayMode getMode() {
            return mode;
        }

        public void setMode(GatewayMode mode) {
            this.mode = Objects.requireNonNull(mode, "mode must not be null");
        }

        public Duration getQueryTimeout() {
            return queryTimeout;
        }

        public void setQueryTimeout(Duration queryTimeout) {
            this.queryTimeout = requirePositive(queryTimeout, "queryTimeout");
        }

        public Duration getCallTimeout() {
            return callTimeout;
        }

        public void setCallTimeout(Duration callTimeout) {
            this.callTimeout = requirePositive(callTimeout, "callTimeout");
        }

        public Integer getRequestThreads() {
            return requestThreads;
        }

        public void setRequestThreads(Integer requestThreads) {
            this.requestThreads = requirePositive(requestThreads, "requestThreads");
        }

        public Integer getRequestQueue() {
            return requestQueue;
        }

        public void setRequestQueue(Integer requestQueue) {
            this.requestQueue = requireNonNegative(requestQueue, "requestQueue");
        }

        public Integer getOutboxThreads() {
            return outboxThreads;
        }

        public void setOutboxThreads(Integer outboxThreads) {
            this.outboxThreads = requirePositive(outboxThreads, "outboxThreads");
        }

        public Integer getOutboxQueue() {
            return outboxQueue;
        }

        public void setOutboxQueue(Integer outboxQueue) {
            this.outboxQueue = requireNonNegative(outboxQueue, "outboxQueue");
        }
    }

    private static Duration requirePositive(Duration value, String name) {
        Objects.requireNonNull(value, name + " must not be null");
        if (value.isZero() || value.isNegative()) {
            throw new IllegalArgumentException(name + " must be positive");
        }
        return value;
    }

    private static int requirePositive(Integer value, String name) {
        Objects.requireNonNull(value, name + " must not be null");
        if (value <= 0) {
            throw new IllegalArgumentException(name + " must be positive");
        }
        return value;
    }

    private static int requireNonNegative(Integer value, String name) {
        Objects.requireNonNull(value, name + " must not be null");
        if (value < 0) {
            throw new IllegalArgumentException(name + " must not be negative");
        }
        return value;
    }
}
