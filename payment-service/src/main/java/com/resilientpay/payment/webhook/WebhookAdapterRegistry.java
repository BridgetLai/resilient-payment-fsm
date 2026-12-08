package com.resilientpay.payment.webhook;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.stereotype.Component;

/** Resolves a webhook adapter by channel without falling back to a different secret. */
@Component
public class WebhookAdapterRegistry {

    private final Map<String, WebhookAdapter> adapters;

    public WebhookAdapterRegistry(List<WebhookAdapter> adapters) {
        Map<String, WebhookAdapter> byChannel = new LinkedHashMap<>();
        for (WebhookAdapter adapter : adapters) {
            WebhookAdapter previous = byChannel.put(adapter.channel(), adapter);
            if (previous != null) {
                throw new IllegalStateException(
                        "Duplicate webhook adapter for channel " + adapter.channel());
            }
        }
        this.adapters = Map.copyOf(byChannel);
    }

    /**
     * Resolves the adapter for one channel.
     *
     * @param channel channel code from the webhook path
     * @return the adapter responsible for that channel
     * @throws UnknownWebhookChannelException when no adapter is registered
     */
    public WebhookAdapter require(String channel) {
        WebhookAdapter adapter = adapters.get(channel);
        if (adapter == null) {
            throw new UnknownWebhookChannelException(Objects.requireNonNullElse(channel, ""));
        }
        return adapter;
    }
}
