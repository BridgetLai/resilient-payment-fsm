package com.resilientpay.payment.webhook;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.resilientpay.payment.domain.context.PaymentEventPayload;
import com.resilientpay.payment.domain.context.RefundEventPayload;
import com.resilientpay.payment.security.VerifiedWebhook;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Verifies channel lookup for webhook adapters. */
class WebhookAdapterRegistryTest {

    @Test
    void resolvesTheAdapterForAnExactChannel() {
        StubAdapter wechat = new StubAdapter("wechat");
        WebhookAdapterRegistry registry = new WebhookAdapterRegistry(List.of(wechat));

        assertThat(registry.require("wechat")).isSameAs(wechat);
    }

    @Test
    void unknownChannelIsRejected() {
        WebhookAdapterRegistry registry =
                new WebhookAdapterRegistry(List.of(new StubAdapter("wechat")));

        assertThatThrownBy(() -> registry.require("unknown"))
                .isInstanceOf(UnknownWebhookChannelException.class);
    }

    @Test
    void duplicateChannelIsRejected() {
        assertThatThrownBy(
                        () ->
                                new WebhookAdapterRegistry(
                                        List.of(
                                                new StubAdapter("wechat"),
                                                new StubAdapter("wechat"))))
                .isInstanceOf(IllegalStateException.class);
    }

    private static final class StubAdapter implements WebhookAdapter {

        private final String channel;

        private StubAdapter(String channel) {
            this.channel = channel;
        }

        @Override
        public String channel() {
            return channel;
        }

        @Override
        public VerifiedWebhook verify(Map<String, String> headers, byte[] rawBody) {
            throw new UnsupportedOperationException();
        }

        @Override
        public PaymentEventPayload parsePayment(byte[] rawBody) {
            throw new UnsupportedOperationException();
        }

        @Override
        public RefundEventPayload parseRefund(byte[] rawBody) {
            throw new UnsupportedOperationException();
        }
    }
}
