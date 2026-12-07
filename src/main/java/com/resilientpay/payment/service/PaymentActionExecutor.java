package com.resilientpay.payment.service;

import com.resilientpay.payment.domain.money.AmountAllocator;
import com.resilientpay.payment.domain.order.OrderEvent;
import com.resilientpay.payment.domain.order.OrderItemSnapshot;
import com.resilientpay.payment.domain.order.OrderSnapshot;
import com.resilientpay.payment.domain.order.OrderState;
import com.resilientpay.payment.domain.refund.RefundStatus;
import com.resilientpay.payment.outbox.AfterCommitDispatcher;
import com.resilientpay.payment.persistence.entity.OrderEntity;
import com.resilientpay.payment.persistence.entity.OrderItemEntity;
import com.resilientpay.payment.persistence.entity.RefundOrderEntity;
import com.resilientpay.payment.persistence.repository.OrderItemRepository;
import com.resilientpay.payment.persistence.repository.RefundOrderRepository;
import jakarta.persistence.EntityManager;
import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Shared implementation for actions that enqueue gateway work, create refunds, allocate money, or
 * record refund facts.
 *
 * <p>Handlers stay small and channel-agnostic; this collaborator owns the common transaction-local
 * persistence and outbox mechanics.
 */
@Component
class PaymentActionExecutor {

    private static final String ORDER_AGGREGATE_TYPE = "ORDER";
    private static final String REFUND_ID_PREFIX = "ABN-";
    private static final String REFUND_TYPE_ABNORMAL = "ABNORMAL";
    private static final String REFUND_TYPE_ITEM = "ITEM";
    private static final String TASK_REFUND = "REFUND";
    private static final String TASK_STATUS_CHECK = "STATUS_CHECK";
    private static final String TASK_CLOSE_ORDER = "CLOSE_ORDER";
    private static final Duration OUTBOX_DELAY = Duration.ofSeconds(10);

    private final OutboxService outbox;
    private final ObjectProvider<AfterCommitDispatcher> afterCommitDispatcher;
    private final RefundOrderRepository refunds;
    private final OrderItemRepository orderItems;
    private final AlertSink alerts;
    private final EntityManager entityManager;
    private final Clock clock;

    PaymentActionExecutor(
            OutboxService outbox,
            ObjectProvider<AfterCommitDispatcher> afterCommitDispatcher,
            RefundOrderRepository refunds,
            OrderItemRepository orderItems,
            AlertSink alerts,
            EntityManager entityManager,
            Clock clock) {
        this.outbox = Objects.requireNonNull(outbox, "outbox");
        this.afterCommitDispatcher =
                Objects.requireNonNull(afterCommitDispatcher, "afterCommitDispatcher");
        this.refunds = Objects.requireNonNull(refunds, "refunds");
        this.orderItems = Objects.requireNonNull(orderItems, "orderItems");
        this.alerts = Objects.requireNonNull(alerts, "alerts");
        this.entityManager = Objects.requireNonNull(entityManager, "entityManager");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    void enqueueRefund(ActionContext context) {
        Map<String, Object> extra =
                context.event() == OrderEvent.APPLY_ITEM_REFUND
                        ? initiateItemRefund(context)
                        : enqueueAbnormalRefund(context);
        enqueueOutbox(TASK_REFUND, context, extra);
    }

    void enqueueStatusCheck(ActionContext context) {
        enqueueOutbox(TASK_STATUS_CHECK, context, Map.of());
    }

    void enqueueCloseOrder(ActionContext context) {
        enqueueOutbox(TASK_CLOSE_ORDER, context, Map.of());
    }

    void recordRefundSettlement(ActionContext context) {
        RefundCommand refundCommand = context.refund();
        if (refundCommand == null) {
            return;
        }
        String refundId = refundCommand.effectiveRefundId();
        Long settledAmountMinor = refundCommand.effectiveAmountMinor();
        if (refundId == null || settledAmountMinor == null) {
            return;
        }
        RefundOrderEntity refund = refunds.findByRefundId(refundId).orElse(null);
        if (refund == null) {
            alerts.raise("REFUND_SETTLEMENT_UNKNOWN", context.detail());
            return;
        }
        refund.setStatus(RefundStatus.REFUND_SUCCESS);
        refund.setSettledAmountMinor(settledAmountMinor);
        refund.setFailureCode(null);
        refunds.saveAndFlush(refund);
        context.detail().put("refundId", refundId);
        context.detail().put("refundSettledAmountMinor", settledAmountMinor);
        context.detail().put("refundStatus", RefundStatus.REFUND_SUCCESS.name());
    }

    void recordRefundFailure(ActionContext context) {
        RefundCommand refundCommand = context.refund();
        if (refundCommand == null) {
            return;
        }
        String refundId = refundCommand.effectiveRefundId();
        if (refundId == null) {
            return;
        }
        RefundOrderEntity refund = refunds.findByRefundId(refundId).orElse(null);
        if (refund == null) {
            alerts.raise("REFUND_FAILURE_UNKNOWN", context.detail());
            return;
        }
        String failureCode = refundCommand.failureCode();
        refund.setFailureCode(failureCode);
        if (context.event() == OrderEvent.REFUND_REJECTED
                || context.event() == OrderEvent.REFUND_FAILED_EXHAUSTED) {
            refund.setStatus(RefundStatus.REFUND_REJECTED);
        }
        refunds.saveAndFlush(refund);
        context.detail().put("refundId", refundId);
        context.detail().put("failureCode", failureCode);
        context.detail().put("refundStatus", refund.getStatus().name());
    }

    void allocatePaidAmount(ActionContext context) {
        Long paidAmountMinor = context.paidAmountMinor();
        if (paidAmountMinor == null) {
            return;
        }
        List<OrderItemEntity> items = orderItems.findByOrderId(context.order().id());
        if (items.isEmpty()) {
            return;
        }
        List<Long> weights =
                items.stream()
                        .map(
                                item -> {
                                    long weight =
                                            Math.multiplyExact(
                                                    item.getUnitPriceMinor(), (long) item.getQty());
                                    return weight > 0 ? weight : (long) item.getQty();
                                })
                        .toList();
        List<Long> shares = AmountAllocator.allocate(paidAmountMinor, weights);
        for (int i = 0; i < items.size(); i++) {
            OrderItemEntity item = items.get(i);
            item.setRefundableQty(item.getQty());
            item.setRefundableAmountMinor(shares.get(i));
        }
        orderItems.saveAllAndFlush(items);
        context.detail().put("allocatedPaidAmountMinor", paidAmountMinor);
    }

    private void enqueueOutbox(
            String taskType, ActionContext context, Map<String, Object> extra) {
        OrderSnapshot order = context.order();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("orderId", order.id());
        payload.put("orderNo", order.orderNo());
        payload.put("event", context.event().name());
        payload.put("reason", context.decision().reason());
        if (context.actor() != null) {
            payload.put("actor", context.actor());
        }
        payload.putAll(extra);

        long outboxId =
                outbox.enqueue(
                        ORDER_AGGREGATE_TYPE,
                        order.id(),
                        taskType,
                        payload,
                        clock.instant().plus(OUTBOX_DELAY));
        registerAfterCommitDispatch(outboxId);
    }

    private Map<String, Object> enqueueAbnormalRefund(ActionContext context) {
        OrderSnapshot order = context.order();
        if (context.decision().target() != OrderState.ABNORMAL_REFUNDING) {
            return Map.of();
        }
        Long actualPaidMinor =
                context.paidAmountMinor() != null
                        ? context.paidAmountMinor()
                        : order.paidAmountMinor();
        if (actualPaidMinor == null) {
            alerts.raise("ABNORMAL_REFUND_AMOUNT_UNKNOWN", context.detail());
            return Map.of();
        }

        List<RefundOrderEntity> existing = refunds.findByOrderId(order.id());
        for (RefundOrderEntity refund : existing) {
            if (refund.getItem() == null) {
                return refundOutboxFields(refund);
            }
        }

        RefundOrderEntity refund = new RefundOrderEntity();
        refund.setRefundId(REFUND_ID_PREFIX + order.orderNo());
        refund.setOrder(entityManager.getReference(OrderEntity.class, order.id()));
        refund.setAmountMinor(actualPaidMinor);
        refund.setRefundedQty(0);
        refund.setStatus(RefundStatus.IN_FLIGHT);
        refunds.saveAndFlush(refund);
        context.detail().put("refundId", refund.getRefundId());
        context.detail().put("refundAmountMinor", refund.getAmountMinor());
        return refundOutboxFields(refund);
    }

    private static Map<String, Object> refundOutboxFields(RefundOrderEntity refund) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("refundId", refund.getRefundId());
        fields.put("refundType", REFUND_TYPE_ABNORMAL);
        fields.put("refundAmountMinor", refund.getAmountMinor());
        return fields;
    }

    private Map<String, Object> initiateItemRefund(ActionContext context) {
        RefundCommand refundCommand = context.refund();
        if (refundCommand == null
                || refundCommand.itemId() == null
                || refundCommand.qty() == null
                || refundCommand.effectiveAmountMinor() == null
                || refundCommand.effectiveRefundId() == null) {
            throw new IllegalArgumentException("Item refund command is incomplete");
        }
        long itemId = refundCommand.itemId();
        int qty = refundCommand.qty();
        long amountMinor = refundCommand.effectiveAmountMinor();
        OrderSnapshot order = context.order();
        OrderItemSnapshot item =
                order.items().stream()
                        .filter(candidate -> candidate.id() == itemId)
                        .findFirst()
                        .orElseThrow(
                                () -> new IllegalArgumentException("Unknown order item: " + itemId));

        if (orderItems.casRefund(itemId, qty, amountMinor, item.version()) != 1) {
            throw new PaymentPipeline.RetryablePipelineException(
                    "Refund deduction conflicted for order "
                            + order.orderNo()
                            + " item "
                            + itemId);
        }

        RefundOrderEntity refund = new RefundOrderEntity();
        refund.setRefundId(refundCommand.effectiveRefundId());
        refund.setOrder(entityManager.getReference(OrderEntity.class, order.id()));
        refund.setItem(entityManager.getReference(OrderItemEntity.class, itemId));
        refund.setAmountMinor(amountMinor);
        refund.setRefundedQty(qty);
        refund.setStatus(RefundStatus.IN_FLIGHT);
        refunds.saveAndFlush(refund);

        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("refundId", refund.getRefundId());
        fields.put("refundType", REFUND_TYPE_ITEM);
        fields.put("refundAmountMinor", refund.getAmountMinor());
        fields.put("refundItemId", itemId);
        fields.put("refundedQty", qty);
        context.detail().putAll(fields);
        return fields;
    }

    private void registerAfterCommitDispatch(long outboxId) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(
                    new TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            afterCommitDispatcher
                                    .getObject()
                                    .dispatchAfterCommitAsync(outboxId);
                        }
                    });
        }
    }
}
