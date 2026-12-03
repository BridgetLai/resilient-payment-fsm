package com.resilientpay.payment.config;

import com.resilientpay.payment.gateway.GatewayMode;
import java.time.Duration;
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

    /** Merchant id attributed by the fake gateway. */
    private String merchantId = "M001";

    /** ISO 4217 currency reported by the fake gateway. */
    private String currency = "CNY";

    /** Initial availability mode of the fake gateway. */
    private GatewayMode mode = GatewayMode.UP;

    public Duration getQueryTimeout() {
        return queryTimeout;
    }

    public void setQueryTimeout(Duration queryTimeout) {
        Objects.requireNonNull(queryTimeout, "queryTimeout must not be null");
        if (queryTimeout.isZero() || queryTimeout.isNegative()) {
            throw new IllegalArgumentException("queryTimeout must be positive");
        }
        this.queryTimeout = queryTimeout;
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
}
