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
 */
@Component
@Primary
public class PaymentGatewayRouter implements PaymentGatewayClient {

    private final Map<String, PaymentGatewayAdapter> adapters;
    private final OrderRepository orders;
    private final RefundOrderRepository refunds;
    private final GatewayProperties properties;

    public PaymentGatewayRouter(
            List<PaymentGatewayAdapter> adapters,
            OrderRepository orders,
            RefundOrderRepository refunds,
            GatewayProperties properties) {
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
    }

    @Override
    public GatewayInitiationResult initiatePayment(InitiatePaymentCommand command) {
        return adapterFor(command.orderNo()).initiatePayment(command);
    }

    @Override
    public GatewayPaymentObservation queryPayment(String orderNo) {
        return adapterFor(orderNo).queryPayment(orderNo);
    }

    @Override
    public GatewayCloseResult closeOrder(String orderNo) {
        return adapterFor(orderNo).closeOrder(orderNo);
    }

    @Override
    public GatewayRefundResult refund(RefundCommand command) {
        return adapterFor(command.orderNo()).refund(command);
    }

    @Override
    public GatewayRefundObservation queryRefund(String refundId) {
        RefundOrderEntity refund = refunds.findByRefundId(refundId).orElse(null);
        String channel = properties.getDefaultChannel();
        if (refund != null) {
            Long orderId = refund.getOrder().getId();
            OrderEntity order = orders.findById(orderId).orElse(null);
            if (order != null) {
                channel = order.getChannel();
            }
        }
        return adapterForChannel(channel).queryRefund(refundId);
    }

    private PaymentGatewayAdapter adapterFor(String orderNo) {
        OrderEntity order = orders.findByOrderNo(orderNo).orElse(null);
        String channel =
                order == null ? properties.getDefaultChannel() : order.getChannel();
        return adapterForChannel(channel);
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
}
