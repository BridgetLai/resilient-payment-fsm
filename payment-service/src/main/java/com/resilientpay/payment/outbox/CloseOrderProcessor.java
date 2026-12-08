package com.resilientpay.payment.outbox;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.resilientpay.payment.domain.context.PaymentEventPayload;
import com.resilientpay.payment.domain.money.Money;
import com.resilientpay.payment.domain.order.ObservationStatus;
import com.resilientpay.payment.domain.order.OrderEvent;
import com.resilientpay.payment.domain.order.OrderState;
import com.resilientpay.payment.gateway.GatewayCloseResult;
import com.resilientpay.payment.gateway.GatewayCloseResult.CloseOutcome;
import com.resilientpay.payment.gateway.GatewayPaymentObservation;
import com.resilientpay.payment.gateway.PaymentGatewayClient;
import com.resilientpay.payment.persistence.entity.OutboxEventEntity;
import com.resilientpay.payment.persistence.repository.OrderRepository;
import com.resilientpay.payment.service.PaymentService;
import com.resilientpay.payment.service.TransitionResult;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Executes one asynchronous system cleanup close.
 *
 * <p>The vendor close result is normalized by the gateway adapter. A confirmed close records
 * {@code gateway_closed}; an already-paid result must be confirmed with a status query and then
 * feeds {@code PAY_SUCCESS} through the normal payment pipeline so the actual paid amount is
 * refunded. Ambiguous results are retried and never trigger a blind refund.
 */
@Component
public class CloseOrderProcessor {

    private final PaymentGatewayClient gateway;
    private final PaymentService payments;
    private final OrderRepository orders;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transactions;

    public CloseOrderProcessor(
            PaymentGatewayClient gateway,
            PaymentService payments,
            OrderRepository orders,
            ObjectMapper objectMapper,
            PlatformTransactionManager transactionManager) {
        this.gateway = Objects.requireNonNull(gateway, "gateway");
        this.payments = Objects.requireNonNull(payments, "payments");
        this.orders = Objects.requireNonNull(orders, "orders");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
        this.transactions =
                new TransactionTemplate(
                        Objects.requireNonNull(transactionManager, "transactionManager"));
    }

    /**
     * Processes one {@code CLOSE_ORDER} outbox row.
     *
     * @param row outbox row carrying the order identifiers
     * @return delivery outcome
     */
    public OutboxDeliveryOutcome process(OutboxEventEntity row) {
        Map<String, Object> payload = payload(row);
        long orderId = number(payload, "orderId");
        String orderNo = text(payload, "orderNo");

        GatewayCloseResult close = gateway.closeOrder(orderNo);
        return switch (close.outcome()) {
            case CLOSED -> {
                markGatewayClosed(orderId);
                yield OutboxDeliveryOutcome.DELIVERED;
            }
            case ALREADY_PAID -> settleAlreadyPaid(orderId, orderNo, close.payment());
            case NEEDS_QUERY -> settleAfterQuery(orderId, orderNo);
            case RETRYABLE_FAILURE -> OutboxDeliveryOutcome.RETRYABLE;
            case NON_RETRYABLE_FAILURE -> OutboxDeliveryOutcome.DEAD_LETTER;
        };
    }

    private OutboxDeliveryOutcome settleAlreadyPaid(
            long orderId, String orderNo, GatewayPaymentObservation payment) {
        GatewayPaymentObservation observation = payment;
        if (!isCompletePaid(observation)) {
            observation = gateway.queryPayment(orderNo);
        }
        return settleObservation(orderId, observation);
    }

    private OutboxDeliveryOutcome settleAfterQuery(long orderId, String orderNo) {
        return settleObservation(orderId, gateway.queryPayment(orderNo));
    }

    private OutboxDeliveryOutcome settleObservation(
            long orderId, GatewayPaymentObservation observation) {
        if (observation == null) {
            return OutboxDeliveryOutcome.RETRYABLE;
        }
        if (observation.status() == ObservationStatus.PAID) {
            return feedPaySuccess(observation)
                    ? OutboxDeliveryOutcome.DELIVERED
                    : OutboxDeliveryOutcome.RETRYABLE;
        }
        if (observation.status() == ObservationStatus.CLOSED) {
            markGatewayClosed(orderId);
            return OutboxDeliveryOutcome.DELIVERED;
        }
        // UNPAID is not a confirmed close, and UNREACHABLE is transient: retry both.
        return OutboxDeliveryOutcome.RETRYABLE;
    }

    private boolean feedPaySuccess(GatewayPaymentObservation observation) {
        if (!isCompletePaid(observation)) {
            return false;
        }
        PaymentEventPayload payload =
                new PaymentEventPayload(
                        UUID.randomUUID().toString(),
                        OrderEvent.PAY_SUCCESS,
                        observation.merchantId(),
                        observation.orderNo(),
                        observation.channelTxId(),
                        new Money(observation.currency(), observation.paidAmountMinor()),
                        observation.observedAt(),
                        null);
        try {
            TransitionResult result = payments.onPaySuccess(payload);
            return result.status() == OrderState.ABNORMAL_REFUNDING
                    || result.status() == OrderState.PAID;
        } catch (RuntimeException ex) {
            return false;
        }
    }

    private void markGatewayClosed(long orderId) {
        transactions.executeWithoutResult(status -> orders.markGatewayClosed(orderId));
    }

    private static boolean isCompletePaid(GatewayPaymentObservation observation) {
        return observation != null
                && observation.status() == ObservationStatus.PAID
                && observation.paidAmountMinor() != null
                && observation.currency() != null
                && observation.merchantId() != null
                && observation.orderNo() != null
                && observation.channelTxId() != null;
    }

    private Map<String, Object> payload(OutboxEventEntity row) {
        try {
            return objectMapper.readValue(
                    row.getPayload(), new TypeReference<Map<String, Object>>() {});
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException(
                    "Could not read outbox payload " + row.getId(), ex);
        }
    }

    private static String text(Map<String, Object> payload, String key) {
        Object value = payload.get(key);
        if (value == null || value.toString().isBlank()) {
            throw new IllegalArgumentException("Outbox payload is missing " + key);
        }
        return value.toString();
    }

    private static long number(Map<String, Object> payload, String key) {
        Object value = payload.get(key);
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value != null) {
            return Long.parseLong(value.toString());
        }
        throw new IllegalArgumentException("Outbox payload is missing " + key);
    }
}
