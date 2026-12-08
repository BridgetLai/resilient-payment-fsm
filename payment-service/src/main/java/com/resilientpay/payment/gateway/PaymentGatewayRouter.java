package com.resilientpay.payment.gateway;

import com.resilientpay.payment.config.GatewayProperties;
import com.resilientpay.payment.persistence.entity.OrderEntity;
import com.resilientpay.payment.persistence.entity.RefundOrderEntity;
import com.resilientpay.payment.persistence.repository.OrderRepository;
import com.resilientpay.payment.persistence.repository.RefundOrderRepository;
import com.resilientpay.payment.service.GatewayUnavailableException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

/**
 * Routes gateway calls to the adapter registered for the order's channel.
 *
 * <p>The core depends on one {@link PaymentGatewayClient}; adding a channel is a new
 * {@link PaymentGatewayAdapter} bean plus channel configuration, not a pipeline or FSM change.
 * An unknown channel falls back to the configured default adapter; if no default exists the call
 * fails closed with {@link GatewayUnavailableException}.
 *
 * <p>Every call runs on the channel's bounded pool. A timeout or a full pool is normalised into
 * the contract — an unreachable observation, a retryable close or refund result, or an
 * unavailable initiation — so one slow channel cannot stall another.
 */
@Component
@Primary
public class PaymentGatewayRouter implements PaymentGatewayClient {

    private static final String CHANNEL_UNAVAILABLE = "CHANNEL_UNAVAILABLE";

    private final Map<String, PaymentGatewayAdapter> adapters;
    private final OrderRepository orders;
    private final RefundOrderRepository refunds;
    private final GatewayProperties properties;
    private final ChannelExecutorRegistry executors;

    public PaymentGatewayRouter(
            List<PaymentGatewayAdapter> adapters,
            OrderRepository orders,
            RefundOrderRepository refunds,
            GatewayProperties properties,
            ChannelExecutorRegistry executors) {
        Map<String, PaymentGatewayAdapter> byChannel = new LinkedHashMap<>();
        for (PaymentGatewayAdapter adapter : adapters) {
            PaymentGatewayAdapter previous = byChannel.put(adapter.channel(), adapter);
            if (previous != null) {
                throw new IllegalStateException(
                        "Duplicate gateway adapter for channel " + adapter.channel());
            }
        }
        this.adapters = Map.copyOf(byChannel);
        this.orders = Objects.requireNonNull(orders, "orders");
        this.refunds = Objects.requireNonNull(refunds, "refunds");
        this.properties = Objects.requireNonNull(properties, "properties");
        this.executors = Objects.requireNonNull(executors, "executors");
    }

    @Override
    public GatewayInitiationResult initiatePayment(InitiatePaymentCommand command) {
        Route route = routeFor(command.orderNo());
        try {
            return executors.call(
                    route.channel(), () -> route.adapter().initiatePayment(command));
        } catch (ChannelTimeoutException | ChannelBusyException ex) {
            throw new GatewayUnavailableException(
                    "Payment initiation for order "
                            + command.orderNo()
                            + " failed: "
                            + CHANNEL_UNAVAILABLE);
        }
    }

    @Override
    public GatewayPaymentObservation queryPayment(String orderNo) {
        Route route = routeFor(orderNo);
        try {
            return executors.call(
                    route.channel(), () -> route.adapter().queryPayment(orderNo));
        } catch (ChannelTimeoutException | ChannelBusyException ex) {
            return GatewayPaymentObservation.unreachable(orderNo);
        }
    }

    @Override
    public GatewayCloseResult closeOrder(String orderNo) {
        Route route = routeFor(orderNo);
        try {
            return executors.call(route.channel(), () -> route.adapter().closeOrder(orderNo));
        } catch (ChannelTimeoutException | ChannelBusyException ex) {
            return GatewayCloseResult.retryableFailure();
        }
    }

    @Override
    public GatewayRefundResult refund(RefundCommand command) {
        Route route = routeFor(command.orderNo());
        try {
            return executors.call(route.channel(), () -> route.adapter().refund(command));
        } catch (ChannelTimeoutException | ChannelBusyException ex) {
            return GatewayRefundResult.retryable(CHANNEL_UNAVAILABLE);
        }
    }

    @Override
    public GatewayRefundObservation queryRefund(String refundId) {
        String channel = channelForRefund(refundId);
        PaymentGatewayAdapter adapter = adapterForChannel(channel);
        try {
            return executors.call(channel, () -> adapter.queryRefund(refundId));
        } catch (ChannelTimeoutException | ChannelBusyException ex) {
            return GatewayRefundObservation.unreachable(refundId);
        }
    }

    private Route routeFor(String orderNo) {
        OrderEntity order = orders.findByOrderNo(orderNo).orElse(null);
        String channel =
                order == null ? properties.getDefaultChannel() : order.getChannel();
        return new Route(channel, adapterForChannel(channel));
    }

    private String channelForRefund(String refundId) {
        RefundOrderEntity refund = refunds.findByRefundId(refundId).orElse(null);
        if (refund == null) {
            return properties.getDefaultChannel();
        }
        Long orderId = refund.getOrder().getId();
        OrderEntity order = orders.findById(orderId).orElse(null);
        return order == null ? properties.getDefaultChannel() : order.getChannel();
    }

    private PaymentGatewayAdapter adapterForChannel(String channel) {
        PaymentGatewayAdapter adapter = adapters.get(channel);
        if (adapter == null) {
            adapter = adapters.get(properties.getDefaultChannel());
        }
        if (adapter == null) {
            throw new GatewayUnavailableException(
                    "No gateway adapter is configured for channel " + channel);
        }
        return adapter;
    }

    private record Route(String channel, PaymentGatewayAdapter adapter) {}
}
