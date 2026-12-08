package com.resilientpay.payment;

import static org.assertj.core.api.Assertions.assertThat;

import com.resilientpay.payment.domain.context.PaymentEventPayload;
import com.resilientpay.payment.domain.context.RefundEventPayload;
import com.resilientpay.payment.domain.money.Money;
import com.resilientpay.payment.domain.order.ObservationStatus;
import com.resilientpay.payment.domain.order.OrderEvent;
import com.resilientpay.payment.domain.refund.RefundFailureKind;
import com.resilientpay.payment.gateway.GatewayCloseResult;
import com.resilientpay.payment.gateway.GatewayInitiationResult;
import com.resilientpay.payment.gateway.GatewayPaymentObservation;
import com.resilientpay.payment.gateway.GatewayRefundObservation;
import com.resilientpay.payment.gateway.GatewayRefundResult;
import com.resilientpay.payment.gateway.InitiatePaymentCommand;
import com.resilientpay.payment.gateway.PaymentGatewayAdapter;
import com.resilientpay.payment.gateway.PaymentGatewayClient;
import com.resilientpay.payment.gateway.RefundCommand;
import com.resilientpay.payment.security.VerifiedWebhook;
import com.resilientpay.payment.webhook.WebhookAdapter;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Guards the published channel SPI boundary: every type a channel team compiles against must be
 * shipped by the channel-spi module, never by the payment-service application module.
 */
class ChannelSpiBoundaryTest {

    @Test
    void shipsTheChannelContractsFromTheSpiModule() {
        // Given
        List<Class<?>> contracts =
                List.of(
                        PaymentGatewayClient.class,
                        PaymentGatewayAdapter.class,
                        InitiatePaymentCommand.class,
                        RefundCommand.class,
                        GatewayInitiationResult.class,
                        GatewayPaymentObservation.class,
                        GatewayCloseResult.class,
                        GatewayRefundResult.class,
                        GatewayRefundObservation.class,
                        WebhookAdapter.class,
                        VerifiedWebhook.class,
                        PaymentEventPayload.class,
                        RefundEventPayload.class,
                        Money.class,
                        OrderEvent.class,
                        ObservationStatus.class,
                        RefundFailureKind.class);

        // When / Then
        assertThat(contracts).allSatisfy(type ->
                assertThat(codeSource(type))
                        .as("code source of %s", type.getName())
                        .contains("channel-spi"));
    }

    private static String codeSource(Class<?> type) {
        return type.getProtectionDomain().getCodeSource().getLocation().toString();
    }
}
