package com.resilientpay.payment.service;

import com.resilientpay.payment.domain.context.ManualResolutionOutcome;
import com.resilientpay.payment.domain.context.RefundEventPayload;
import com.resilientpay.payment.domain.money.RefundMath;
import com.resilientpay.payment.domain.order.OrderEvent;
import com.resilientpay.payment.domain.order.OrderItemSnapshot;
import com.resilientpay.payment.domain.order.OrderState;
import com.resilientpay.payment.domain.refund.RefundSnapshot;
import com.resilientpay.payment.domain.refund.RefundFailureKind;
import com.resilientpay.payment.persistence.entity.OrderEntity;
import com.resilientpay.payment.persistence.entity.OrderItemEntity;
import com.resilientpay.payment.persistence.entity.RefundOrderEntity;
import com.resilientpay.payment.persistence.repository.OrderItemRepository;
import com.resilientpay.payment.persistence.repository.OrderRepository;
import com.resilientpay.payment.persistence.repository.RefundOrderRepository;
import com.resilientpay.payment.web.AuthPrincipal;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * Item refund initiation, refund callback settlement, and manual refund resolution.
 *
 * <p>Initiation validates the requested quantity and money against the current item, acquires the
 * refund-only cooldown, and lets the payment pipeline apply the FSM transition, CAS deduction,
 * refund row, audit, and outbox task in one transaction. Refund callbacks are classified by the
 * gateway failure code: retryable failures stay in flight, non-retryable rejections drive the order
 * into manual handling. The order-level abnormal refund path remains in {@link PaymentPipeline}.
 */
@Service
public class RefundService {

    private static final int LOCK_RETRY_ATTEMPTS = 5;
    private static final long LOCK_RETRY_SLEEP_MILLIS = 25L;
    private static final String SCOPE_CREATE = "refund:create";
    private static final String SCOPE_RESOLVE = "refund:resolve";
    private static final String SCOPE_WRITE_OFF = "refund:writeoff";
    private static final String ACTOR_WEBHOOK = "webhook";
    private static final String REFUND_ID_PREFIX = "RF-";

    private final PaymentPipeline pipeline;
    private final OrderRepository orders;
    private final OrderItemRepository orderItems;
    private final RefundOrderRepository refunds;
    private final AlertSink alerts;
    private final Clock clock;

    public RefundService(
            PaymentPipeline pipeline,
            OrderRepository orders,
            OrderItemRepository orderItems,
            RefundOrderRepository refunds,
            AlertSink alerts,
            Clock clock) {
        this.pipeline = Objects.requireNonNull(pipeline, "pipeline");
        this.orders = Objects.requireNonNull(orders, "orders");
        this.orderItems = Objects.requireNonNull(orderItems, "orderItems");
        this.refunds = Objects.requireNonNull(refunds, "refunds");
        this.alerts = Objects.requireNonNull(alerts, "alerts");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * Applies a definitive refund submission failure.
     *
     * <p>A non-retryable rejection drives rule 14b immediately. Retry exhaustion drives rule 14c
     * with the consumed retry count so the FSM guard sees the real attempt count.
     *
     * @param orderNo merchant order number
     * @param refundId refund identifier used as the gateway idempotency key
     * @param failureCode provider failure code, or a synthetic exhaustion reason
     * @param exhausted whether the retry budget is exhausted rather than non-retryable
     * @return resulting order state and decision
     */
    public TransitionResult recordSubmissionFailure(
            String orderNo, String refundId, String failureCode, boolean exhausted) {
        OrderEvent event =
                exhausted ? OrderEvent.REFUND_FAILED_EXHAUSTED : OrderEvent.REFUND_REJECTED;
        RefundEventPayload payload =
                new RefundEventPayload(
                        UUID.randomUUID().toString(),
                        OrderEvent.REFUND_CALLBACK_FAILED,
                        null,
                        orderNo,
                        refundId,
                        null,
                        failureCode,
                        clock.instant(),
                        RefundFailureKind.NON_RETRYABLE);
        return dispatch(
                TriggerCommand.forRefund(
                        event,
                        orderNo,
                        RefundCommand.forCallback(payload),
                        false,
                        "outbox",
                        failureCode,
                        exhausted ? PaymentPipeline.MAX_RETRY_COUNT : 0));
    }

    /**
     * Initiates an item-level refund and returns the created refund snapshot.
     *
     * @param orderNo merchant order number
     * @param itemId order item to refund
     * @param qty quantity to refund
     * @param force whether the refund cooldown is bypassed by a manager action
     * @param principal authenticated POS caller
     * @return persisted refund snapshot
     * @throws OverRefundException when the quantity or money exceeds the item's refundable balance
     * @throws ForbiddenException when the caller lacks the refund-create scope or order visibility
     */
    public RefundSnapshot initiateItemRefund(
            String orderNo, long itemId, int qty, boolean force, AuthPrincipal principal) {
        requireScope(principal, SCOPE_CREATE);
        OrderEntity order =
                orders.findByOrderNo(orderNo)
                        .orElseThrow(() -> new OrderNotFoundException(orderNo));
        requireVisible(order, principal);

        OrderItemEntity item = findItem(order.getId(), itemId);
        long amountMinor = refundAmount(item, qty);

        if (!pipeline.applyRefundCooldown(order.getId(), itemId, qty, force)) {
            throw new RefundCooldownException("Refund cooldown is active for item " + itemId);
        }

        String refundId = REFUND_ID_PREFIX + UUID.randomUUID();
        TriggerCommand command =
                TriggerCommand.forRefund(
                        OrderEvent.APPLY_ITEM_REFUND,
                        orderNo,
                        RefundCommand.forItemRefund(itemId, qty, amountMinor, refundId),
                        false,
                        actor(principal),
                        null);
        TransitionResult result = dispatch(command);
        result.requireAccepted();
        if (result.status() != OrderState.REFUNDING) {
            throw new InvalidTransitionException(
                    "Item refund did not start: " + result.decision().reason());
        }

        RefundOrderEntity stored =
                refunds.findByRefundId(refundId)
                        .orElseThrow(
                                () ->
                                        new IllegalStateException(
                                                "Refund row was not created: " + refundId));
        return new RefundSnapshot(
                stored.getId(),
                stored.getRefundId(),
                order.getId(),
                itemId,
                stored.getAmountMinor(),
                stored.getRefundedQty(),
                stored.getStatus(),
                stored.getFailureCode(),
                stored.getVersion());
    }

    /**
     * Applies a verified refund callback through the pipeline.
     *
     * @param payload verified refund callback
     * @return resulting order state and decision
     * @throws OrderNotFoundException when the order is unknown
     */
    public TransitionResult onRefundCallback(RefundEventPayload payload) {
        Objects.requireNonNull(payload, "payload");
        OrderEntity order =
                orders.findByOrderNo(payload.orderNo())
                        .orElseThrow(() -> new OrderNotFoundException(payload.orderNo()));
        if (payload.merchantId() == null
                || !payload.merchantId().equals(order.getChannelMerchantId())) {
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("orderNo", payload.orderNo());
            detail.put("refundId", payload.refundId());
            detail.put("callbackMerchantId", payload.merchantId());
            detail.put("channelMerchantId", order.getChannelMerchantId());
            alerts.raise(AlertSink.INVARIANT_MERCHANT_MISMATCH, detail);
            throw new IllegalArgumentException(
                    "Refund callback merchant does not match the order channel merchant for "
                            + payload.orderNo());
        }
        OrderEvent event = classify(payload);
        return dispatch(
                TriggerCommand.forRefund(
                        event,
                        payload.orderNo(),
                        RefundCommand.forCallback(payload),
                        false,
                        ACTOR_WEBHOOK,
                        payload.failureCode()));
    }

    /**
     * Resolves an order frozen in {@code REFUND_MANUAL_REQUIRED}.
     *
     * @param orderNo merchant order number
     * @param outcome operator outcome
     * @param note operator note, or {@code null}
     * @param writeOffAmountMinor write-off amount, or {@code null}; ledger persistence is outside
     *     this slice
     * @param principal authenticated finance/operations caller
     * @return resulting order state and decision
     * @throws ForbiddenException when the caller lacks the refund-resolve scope
     */
    public TransitionResult manualResolve(
            String orderNo,
            ManualResolutionOutcome outcome,
            String note,
            Long writeOffAmountMinor,
            AuthPrincipal principal) {
        requireScope(principal, SCOPE_RESOLVE);
        Objects.requireNonNull(outcome, "outcome");
        OrderEntity order =
                orders.findByOrderNo(orderNo)
                        .orElseThrow(() -> new OrderNotFoundException(orderNo));
        requireVisible(order, principal);

        boolean approvalValid =
                outcome == ManualResolutionOutcome.WRITTEN_OFF
                        && (principal.manager() || principal.hasScope(SCOPE_WRITE_OFF));
        return dispatch(
                TriggerCommand.forRefund(
                        OrderEvent.MANUAL_REFUND_RESOLVED,
                        orderNo,
                        RefundCommand.forManualResolution(outcome),
                        approvalValid,
                        actor(principal),
                        note));
    }

    private TransitionResult dispatch(TriggerCommand command) {
        PaymentPipeline.RetryablePipelineException last = null;
        for (int attempt = 0; attempt < LOCK_RETRY_ATTEMPTS; attempt++) {
            try {
                return pipeline.handle(command);
            } catch (PaymentPipeline.RetryablePipelineException contention) {
                last = contention;
                if (attempt + 1 < LOCK_RETRY_ATTEMPTS) {
                    try {
                        Thread.sleep(LOCK_RETRY_SLEEP_MILLIS);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw contention;
                    }
                }
            }
        }
        throw Objects.requireNonNull(last, "retryable failure");
    }

    private OrderItemEntity findItem(long orderId, long itemId) {
        return orderItems.findByOrderId(orderId).stream()
                .filter(item -> item.getId() != null && item.getId() == itemId)
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown order item: " + itemId));
    }

    private static long refundAmount(OrderItemEntity item, int qty) {
        if (qty <= 0) {
            throw new OverRefundException("Refund quantity must be positive: " + qty);
        }
        if (qty > item.getRefundableQty()) {
            throw new OverRefundException(
                    "Refund quantity "
                            + qty
                            + " exceeds refundable quantity "
                            + item.getRefundableQty());
        }
        long amountMinor;
        try {
            amountMinor = RefundMath.refundAmountForQty(toSnapshot(item), qty);
        } catch (IllegalArgumentException ex) {
            throw new OverRefundException(ex.getMessage());
        }
        if (amountMinor > item.getRefundableAmountMinor()) {
            throw new OverRefundException(
                    "Refund amount "
                            + amountMinor
                            + " exceeds refundable amount "
                            + item.getRefundableAmountMinor());
        }
        return amountMinor;
    }

    private static OrderItemSnapshot toSnapshot(OrderItemEntity item) {
        return new OrderItemSnapshot(
                item.getId(),
                item.getSku(),
                item.getQty(),
                item.getUnitPriceMinor(),
                item.getRefundableQty(),
                item.getRefundableAmountMinor(),
                item.getVersion());
    }

    private static OrderEvent classify(RefundEventPayload payload) {
        if (payload.eventType() == OrderEvent.REFUND_CALLBACK_SUCCESS) {
            return OrderEvent.REFUND_CALLBACK_SUCCESS;
        }
        if (payload.eventType() == OrderEvent.REFUND_CALLBACK_FAILED) {
            // The channel adapter classifies the vendor code before it reaches the core. A missing
            // classification fails safe to manual handling rather than retrying forever.
            return payload.failureKind() == RefundFailureKind.RETRYABLE
                    ? OrderEvent.REFUND_CALLBACK_FAILED
                    : OrderEvent.REFUND_REJECTED;
        }
        throw new IllegalArgumentException(
                "Unsupported refund callback event: " + payload.eventType());
    }

    private static void requireScope(AuthPrincipal principal, String scope) {
        if (principal == null || !principal.hasScope(scope)) {
            throw new ForbiddenException("Missing required scope: " + scope);
        }
    }

    private static void requireVisible(OrderEntity order, AuthPrincipal principal) {
        if (principal == null) {
            throw new ForbiddenException("An authenticated principal is required");
        }
        if (principal.merchantId() != null
                && !principal.merchantId().equals(order.getMerchantId())) {
            throw new ForbiddenException("Order is not visible to this merchant");
        }
        if (principal.storeId() != null && !principal.storeId().equals(order.getStoreId())) {
            throw new ForbiddenException("Order belongs to a different store");
        }
        if (principal.terminalId() != null
                && !principal.terminalId().equals(order.getTerminalId())) {
            throw new ForbiddenException("Order belongs to a different terminal");
        }
    }

    private static String actor(AuthPrincipal principal) {
        if (principal == null) {
            return "system";
        }
        if (principal.terminalId() != null && !principal.terminalId().isBlank()) {
            return principal.terminalId();
        }
        if (principal.storeId() != null && !principal.storeId().isBlank()) {
            return principal.storeId();
        }
        if (principal.merchantId() != null && !principal.merchantId().isBlank()) {
            return principal.merchantId();
        }
        return "operator";
    }
}
