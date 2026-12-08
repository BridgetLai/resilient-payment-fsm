package com.resilientpay.payment.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.resilientpay.payment.gateway.GatewayMode;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Verifies per-channel gateway configuration and default fallback. */
class GatewayPropertiesTest {

    @Test
    void unknownChannelFallsBackToGatewayDefaults() {
        GatewayProperties properties = new GatewayProperties();
        properties.setMerchantId("M001");
        properties.setCurrency("CNY");
        properties.setMode(GatewayMode.UP);
        properties.setQueryTimeout(Duration.ofSeconds(3));

        GatewayProperties.ChannelConfig channel = properties.channel("unknown");

        assertThat(channel.getMerchantId()).isEqualTo("M001");
        assertThat(channel.getCurrency()).isEqualTo("CNY");
        assertThat(channel.getMode()).isEqualTo(GatewayMode.UP);
        assertThat(channel.getQueryTimeout()).isEqualTo(Duration.ofSeconds(3));
    }

    @Test
    void configuredChannelOverridesDefaults() {
        GatewayProperties properties = new GatewayProperties();
        properties.setMerchantId("M001");
        properties.setCurrency("CNY");

        GatewayProperties.ChannelConfig channel = new GatewayProperties.ChannelConfig();
        channel.setMerchantId("M002");
        channel.setCurrency("CNY");
        channel.setMode(GatewayMode.DOWN);
        channel.setQueryTimeout(Duration.ofSeconds(5));
        properties.setChannels(Map.of("jdpay", channel));

        GatewayProperties.ChannelConfig configured = properties.channel("jdpay");

        assertThat(configured.getMerchantId()).isEqualTo("M002");
        assertThat(configured.getMode()).isEqualTo(GatewayMode.DOWN);
        assertThat(configured.getQueryTimeout()).isEqualTo(Duration.ofSeconds(5));
    }
}
