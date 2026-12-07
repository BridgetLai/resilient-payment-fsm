package com.resilientpay.payment.service;

import com.resilientpay.payment.domain.context.PaymentEventPayload;
import com.resilientpay.payment.domain.context.RefundEventPayload;
import com.resilientpay.payment.domain.context.TransitionContext;
import com.resilientpay.payment.domain.money.AmountAllocator;
import com.resilientpay.payment.domain.order.GatewayObservation;
import com.resilientpay.payment.domain.order.OrderEvent;
import com.resilientpay.payment.domain.order.OrderItemSnapshot;
import com.resilientpay.payment.domain.order.OrderSnapshot;
import com.resilientpay.payment.domain.order.OrderState;
import com.resilientpay.payment.domain.refund.RefundStatus;
import com.resilientpay.payment.fsm.ActionType;
import com.resilientpay.payment.fsm.FsmEngine;
import com.resilientpay.payment.fsm.TransitionDecision;
import com.resilientpay.payment.fsm.TransitionKind;
import com.resilientpay.payment.fsm.TransitionOutcome;
import com.resilientpay.payment.gateway.GatewayPaymentObservation;
import com.resilientpay.payment.gateway.PaymentGatewayClient;
import com.resilientpay.payment.outbox.AfterCommitDispatcher;
import com.resilientpay.payment.persistence.entity.OrderEntity;
import com.resilientpay.payment.persistence.entity.OrderItemEntity;
import com.resilientpay.payment.persistence.entity.RefundOrderEntity;
import com.resilientpay.payment.persistence.mapper.OrderMapper;
import com.resilientpay.payment.persistence.repository.OrderItemRepository;
import com.resilientpay.payment.persistence.repository.OrderRepository;
import com.resilientpay.payment.persistence.repository.RefundOrderRepository;
import com.resilientpay.payment.redis.DistributedLock;
import com.resilientpay.payment.redis.IdempotencyFilter;
import com.resilientpay.payment.redis.RedisKeys;
import com.resilientpay.payment.redis.RefundCooldownFilter;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.NoResultException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Five-layer entry point for every non-creation order trigger.
 *
 * <p>Layer 1 is idempotency/cooldown, Layer 2 the owner-token lock, Layer 3 one short local
 * transaction (load, decide, CAS, actions, outbox, audit, after-commit registration), and Layer 4
 * asynchronous delivery. This skeleton implements Layers 1-3 and registers the after-commit seam;
 * Gateway I/O is performed before the lock is acquired and never inside the transaction.
 *
 * <p>Order-creation idempotency is scoped to the creation path in {@code OrderService} (Task 15).
 * Applying the order-number key to later triggers would suppress legitimate events, so it is not
 * used here. The refund-only cooldown needs the refund item and quantity, which this skeleton's
 * {@link TriggerCommand} does not carry; refund initiation owns that path and can call
 * {@link #applyRefundCooldown(long, long, int, boolean)}.
 */
@Service
public class PaymentPipeline {

    /** Short lease covering only the local transaction, never a gateway call. */
    static final Duration LOCK_TTL = Duration.ofSeconds(5);

    /** Retry limit from the reconciliation contract; the outbox processor supplies real counts. */
    public static final int MAX_RETRY_COUNT = 6;

    private static final String ORDER_AGGREGATE_TYPE = "ORDER";
    private static final Duration OUTBOX_DELAY = Duration.ofSeconds(10);
    private static final String REFUND_ID_PREFIX = "ABN-";
    private static final String REFUND_TYPE_ABNORMAL = "ABNORMAL";
    private static final String REFUND_TYPE_ITEM = "ITEM";
    private static final String TASK_REFUND = "REFUND";
    private static final String TASK_STATUS_CHECK = "STATUS_CHECK";
    private static final String TASK_CLOSE_ORDER = "CLOSE_ORDER";
    private static final String OUTCOME_INVALID_TRANSITION = "INVALID_TRANSITION";

    private final DistributedLock lock;
    private final OrderRepository orders;
    private final OrderMapper mapper;
    private final FsmEngine engine;
    private final AuditService audits;
    private final InventoryService inventory;
    private final OutboxService outbox;
    private final ObjectProvider<AfterCommitDispatcher> afterCommitDispatcher;
    private final RefundOrderRepository refunds;
    private final OrderItemRepository orderItems;
    private final AlertSink alerts;
    private final PaymentGatewayClient gateway;
    private final TransactionTemplate transactions;
    private final EntityManager entityManager;
    private final Clock clock;

    /**
     * Injected for the creation path (Task 15). It is deliberately not applied to non-creation
     * triggers; see the class Javadoc.
     */
    private final IdempotencyFilter idempotencyFilter;

    /** Injected for the refund-initiation path; see {@link #applyRefundCooldown}. */
    private final RefundCooldownFilter refundCooldownFilter;

    public PaymentPipeline(
            DistributedLock lock,
            OrderRepository orders,
            OrderMapper mapper,
            FsmEngine engine,
            AuditService audits,
            InventoryService inventory,
            OutboxService outbox,
            ObjectProvider<AfterCommitDispatcher> afterCommitDispatcher,
            RefundOrderRepository refunds,
            OrderItemRepository orderItems,
            AlertSink alerts,
            PaymentGatewayClient gateway,
            PlatformTransactionManager transactionManager,
            EntityManager entityManager,
            Clock clock,
            IdempotencyFilter idempotencyFilter,
            RefundCooldownFilter refundCooldownFilter) {
        this.lock = Objects.requireNonNull(lock, "lock");
        this.orders = Objects.requireNonNull(orders, "orders");
        this.mapper = Objects.requireNonNull(mapper, "mapper");
        this.engine = Objects.requireNonNull(engine, "engine");
        this.audits = Objects.requireNonNull(audits, "audits");
        this.inventory = Objects.requireNonNull(inventory, "inventory");
        this.outbox = Objects.requireNonNull(outbox, "outbox");
        this.afterCommitDispatcher =
                Objects.requireNonNull(afterCommitDispatcher, "afterCommitDispatcher");
        this.refunds = Objects.requireNonNull(refunds, "refunds");
        this.orderItems = Objects.requireNonNull(orderItems, "orderItems");
        this.alerts = Objects.requireNonNull(alerts, "alerts");
        this.gateway = Objects.requireNonNull(gateway, "gateway");
        this.entityManager = Objects.requireNonNull(entityManager, "entityManager");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.idempotencyFilter = Objects.requireNonNull(idempotencyFilter, "idempotencyFilter");
        this.refundCooldownFilter =
                Objects.requireNonNull(refundCooldownFilter, "refundCooldownFilter");
        this.transactions =
                new TransactionTemplate(
                        Objects.requireNonNull(transactionManager, "transactionManager"));
    }

    /**
     * Processes one trigger through the pipeline.
     *
     * @param command trigger describing the event, order, and verified payload
     * @return resulting order state and FSM decision
     * @throws IllegalArgumentException when the order number is unknown
     * @throws RetryablePipelineException when the lock is contended or the order changes twice
     */
    public TransitionResult handle(TriggerCommand command) {
        Objects.requireNonNull(command, "command");
        OrderEntity existing =
                orders.findByOrderNo(command.orderNo())
                        .orElseThrow(
                                () ->
                                        new IllegalArgumentException(
                                                "Unknown order: " + command.orderNo()));
        long orderId = existing.getId();

        // Layer 1: no order-number idempotency key on non-creation triggers. The refund-only
        // cooldown requires a refund item/quantity that this skeleton's command does not carry.

        GatewayObservation observation = command.observation();
        if (observation == null && requiresGatewayObservation(command.event())) {
            observation = toDomain(gateway.queryPayment(command.orderNo()));
        }

        // Layer 2: short owner-token lock; acquisition has a bounded ~200 ms spin.
        DistributedLock.LockHandle handle =
                lock.tryLock(RedisKeys.orderLock(orderId), LOCK_TTL)
                        .orElseThrow(
                                () ->
                                        new RetryablePipelineException(
                                                "Could not acquire order lock for " + orderId));
        try {
            // Layer 3: one short transaction; the lock is released in finally, outside it.
            Instant now = clock.instant();
            GatewayObservation effectiveObservation = observation;
            TransitionResult result =
                    transactions.execute(status -> process(command, effectiveObservation, now));
            return Objects.requireNonNull(result, "transaction result");
        } finally {
            handle.release();
        }
    }

    /**
     * Applies the refund-only Layer 1 cooldown.
     *
     * <p>Exposed package-private so the refund-initiation path (which knows the target item and
     * quantity) can reuse the same filter and key contract.
     *
     * @param orderId local order id
     * @param itemId target order item id
     * @param qty refund quantity
     * @param force when true the cooldown is bypassed
     * @return true when the request may proceed
     */
    boolean applyRefundCooldown(long orderId, long itemId, int qty, boolean force) {
        return refundCooldownFilter.tryAcquire(orderId, itemId, qty, force);
    }

    private TransitionResult process(
            TriggerCommand command, GatewayObservation observation, Instant now) {
        OrderSnapshot snapshot = loadSnapshot(command.orderNo(), false);
        Evaluation evaluation = evaluate(command, snapshot, observation, now);
        TransitionDecision decision =
                engine.decide(snapshot.status(), command.event(), evaluation.context());

        if (decision.outcome() == TransitionOutcome.REJECT) {
            auditRejected(snapshot, command, decision, observation);
            return TransitionResult.of(snapshot.status(), decision);
        }
        if (decision.outcome() == TransitionOutcome.SAME_STATE) {
            completeSameState(snapshot, command, decision, observation, evaluation.claimed());
            return TransitionResult.of(snapshot.status(), decision);
        }

        if (cas(snapshot, decision, evaluation.claimed())) {
            completeMove(snapshot, command, decision, observation, evaluation.claimed());
            return TransitionResult.of(decision.target(), decision);
        }

        // A CAS conflict is re-read once with a locking read, because under MySQL REPEATABLE READ
        // a plain same-transaction re-read could still return the pre-conflict snapshot.
        OrderSnapshot fresh = loadSnapshot(command.orderNo(), true);
        Evaluation reEvaluation = evaluate(command, fresh, observation, now);
        TransitionDecision second =
                engine.decide(fresh.status(), command.event(), reEvaluation.context());

        if (second.outcome() == TransitionOutcome.REJECT) {
            auditRejected(fresh, command, second, observation);
            return TransitionResult.of(fresh.status(), second);
        }
        if (second.outcome() == TransitionOutcome.SAME_STATE) {
            completeSameState(fresh, command, second, observation, reEvaluation.claimed());
            return TransitionResult.of(fresh.status(), second);
        }
        if (!cas(fresh, second, reEvaluation.claimed())) {
            throw new RetryablePipelineException(
                    "Order "
                            + command.orderNo()
                            + " changed twice while processing "
                            + command.event());
        }
        completeMove(fresh, command, second, observation, reEvaluation.claimed());
        return TransitionResult.of(second.target(), second);
    }

    private Evaluation evaluate(
            TriggerCommand command,
            OrderSnapshot snapshot,
            GatewayObservation observation,
            Instant now) {
        Claimed claimed = claimed(command, observation);
        boolean amountMatch = amountMatches(snapshot, claimed);
        boolean timeoutElapsed = !now.isBefore(snapshot.paymentTimeoutAt());
        RefundCommand refund = command.refund();
        TransitionContext context =
                new TransitionContext(
                        snapshot,
                        snapshot.refunds(),
                        observation,
                        claimed.paidAmountMinor(),
                        claimed.currency(),
                        claimed.merchantId(),
                        claimed.orderNo(),
                        claimed.channelTxId(),
                        amountMatch,
                        timeoutElapsed,
                        command.managerOverrideValid(),
                        command.approvalValid(),
                        command.retryCount(),
                        MAX_RETRY_COUNT,
                        refund == null ? null : refund.qty(),
                        refund == null ? null : refund.effectiveAmountMinor(),
                        refund == null ? null : refund.itemId(),
                        refund == null ? null : refund.effectiveRefundId(),
                        refund == null ? null : refund.resolution(),
                        now);
        return new Evaluation(context, claimed);
    }

    private static Claimed claimed(TriggerCommand command, GatewayObservation observation) {
        PaymentEventPayload payload = command.payload();
        Long paidAmountMinor = null;
        String currency = null;
        String merchantId = null;
        String orderNo = null;
        String channelTxId = null;

        if (payload != null) {
            if (payload.paidAmount() != null) {
                paidAmountMinor = payload.paidAmount().amountMinor();
                currency = payload.paidAmount().currency();
            }
            merchantId = payload.merchantId();
            orderNo = payload.orderNo();
            channelTxId = payload.channelTxId();
        }
        RefundEventPayload refundPayload =
                command.refund() == null ? null : command.refund().callback();
        if (refundPayload != null) {
            merchantId = refundPayload.merchantId();
            orderNo = refundPayload.orderNo();
        }
        if (observation != null) {
            if (paidAmountMinor == null) {
                paidAmountMinor = observation.paidAmountMinor();
            }
            if (currency == null) {
                currency = observation.currency();
            }
            if (merchantId == null) {
                merchantId = observation.merchantId();
            }
            if (orderNo == null) {
                orderNo = observation.orderNo();
            }
            if (channelTxId == null) {
                channelTxId = observation.channelTxId();
            }
        }
        return new Claimed(paidAmountMinor, currency, merchantId, orderNo, channelTxId);
    }

    private static boolean amountMatches(OrderSnapshot order, Claimed claimed) {
        return claimed.paidAmountMinor() != null
                && claimed.paidAmountMinor().longValue() == order.orderAmountMinor()
                && claimed.currency() != null
                && claimed.currency().equals(order.currency())
                && claimed.merchantId() != null
                && claimed.merchantId().equals(order.merchantId())
                && claimed.orderNo() != null
                && claimed.orderNo().equals(order.orderNo())
                && claimed.channelTxId() != null
                && claimed.channelTxId().equals(order.channelTxId());
    }

    private boolean cas(
            OrderSnapshot snapshot, TransitionDecision decision, Claimed claimed) {
        boolean needReconcile = needReconcile(snapshot, decision);
        Long paidAmountMinor = claimed.paidAmountMinor();
        // Only persist the channel transaction id together with a captured amount; a failure
        // callback's transaction id must never overwrite the correlation recorded at submission.
        String channelTxId = paidAmountMinor != null ? claimed.channelTxId() : null;
        return orders.casStatus(
                        snapshot.id(),
                        snapshot.status(),
                        snapshot.version(),
                        decision.target(),
                        needReconcile,
                        snapshot.gatewayClosed(),
                        paidAmountMinor,
                        channelTxId)
                == 1;
    }

    private static boolean needReconcile(OrderSnapshot snapshot, TransitionDecision decision) {
        if (decision.kind() == TransitionKind.NEEDS_QUERY) {
            return true;
        }
        if (decision.target() == OrderState.ABNORMAL_REFUNDING) {
            // Rule 10 clears the flag when a late payment re-enters the refund loop.
            return false;
        }
        return snapshot.needReconcile();
    }

    private void completeMove(
            OrderSnapshot snapshot,
            TriggerCommand command,
            TransitionDecision decision,
            GatewayObservation observation,
            Claimed claimed) {
        Map<String, Object> detail = detail(command, decision, observation, claimed);
        applyActions(decision.actions(), snapshot, command, decision, claimed, detail);
        audits.record(
                snapshot.id(),
                command.event().name(),
                snapshot.status(),
                decision.target(),
                decision.kind().name(),
                command.actor(),
                detail);
    }

    private void completeSameState(
            OrderSnapshot snapshot,
            TriggerCommand command,
            TransitionDecision decision,
            GatewayObservation observation,
            Claimed claimed) {
        Map<String, Object> detail = detail(command, decision, observation, claimed);
        applyActions(decision.actions(), snapshot, command, decision, claimed, detail);
        // Idempotent repeats are recorded under a distinct event name so the first accepted
        // transition stays the single audit fact per event; the row itself is still written.
        String event =
                decision.kind() == TransitionKind.IDEMPOTENT
                        ? command.event().name() + "_DUPLICATE"
                        : command.event().name();
        audits.record(
                snapshot.id(),
                event,
                snapshot.status(),
                decision.target(),
                decision.kind().name(),
                command.actor(),
                detail);
    }

    private void auditRejected(
            OrderSnapshot snapshot,
            TriggerCommand command,
            TransitionDecision decision,
            GatewayObservation observation) {
        Map<String, Object> detail =
                detail(command, decision, observation, claimed(command, observation));
        audits.recordRejected(
                snapshot.id(), command.event().name(), OUTCOME_INVALID_TRANSITION, detail);
    }

    private void applyActions(
            Set<ActionType> actions,
            OrderSnapshot snapshot,
            TriggerCommand command,
            TransitionDecision decision,
            Claimed claimed,
            Map<String, Object> detail) {
        for (ActionType action : actions) {
            switch (action) {
                case AUDIT -> {
                    // Written by completeMove/completeSameState after the actions run.
                }
                case RELEASE_INVENTORY -> {
                    inventory.release(snapshot.id());
                    detail.put("inventory", "RELEASED");
                }
                case CONSUME_INVENTORY -> {
                    inventory.consume(snapshot.id());
                    detail.put("inventory", "CONSUMED");
                }
                case ENQUEUE_REFUND -> {
                    Map<String, Object> refundDetail =
                            command.event() == OrderEvent.APPLY_ITEM_REFUND
                                    ? initiateItemRefund(snapshot, command, detail)
                                    : enqueueRefund(snapshot, decision, claimed, detail);
                    enqueueOutbox(TASK_REFUND, snapshot, command, decision, refundDetail);
                }
                case ENQUEUE_STATUS_CHECK ->
                        enqueueOutbox(
                                TASK_STATUS_CHECK, snapshot, command, decision, Map.of());
                case ENQUEUE_CLOSE_ORDER ->
                        enqueueOutbox(
                                TASK_CLOSE_ORDER, snapshot, command, decision, Map.of());
                case RAISE_ALERT -> {
                    alerts.raise(decision.reason(), detail);
                    detail.put("alert", true);
                    detail.put("alertReason", decision.reason());
                }
                case ALLOCATE_PAID_AMOUNT -> allocatePaidAmount(snapshot, claimed, detail);
                case CLEAR_RECONCILE -> {
                    orders.clearNeedReconcile(snapshot.id());
                    detail.put("needReconcile", "CLEARED");
                }
                case SET_RECONCILE -> {
                    orders.setNeedReconcile(snapshot.id());
                    detail.put("needReconcile", "SET");
                }
                case REFRESH_READ_CACHE -> {
                    // Task 16/19: refresh cache:order:{orderNo} after commit.
                }
                case RECORD_REFUND_SETTLEMENT -> recordRefundSettlement(command, detail);
                case RECORD_REFUND_FAILURE -> recordRefundFailure(command, detail);
            }
        }
    }

    private void enqueueOutbox(
            String taskType,
            OrderSnapshot snapshot,
            TriggerCommand command,
            TransitionDecision decision,
            Map<String, Object> extra) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("orderId", snapshot.id());
        payload.put("orderNo", snapshot.orderNo());
        payload.put("event", command.event().name());
        payload.put("reason", decision.reason());
        if (command.actor() != null) {
            payload.put("actor", command.actor());
        }
        payload.putAll(extra);

        long outboxId =
                outbox.enqueue(
                        ORDER_AGGREGATE_TYPE,
                        snapshot.id(),
                        taskType,
                        payload,
                        clock.instant().plus(OUTBOX_DELAY));
        registerAfterCommitDispatch(outboxId);
    }

    /**
     * Creates the order-level refund required by an abnormal refunding transition and returns the
     * extra outbox fields that identify it.
     *
     * <p>Item refunds (rule 12) create their own refund aggregate in a later task; this method only
     * acts when the FSM target is {@code ABNORMAL_REFUNDING}. The refund covers the actual paid
     * amount, never the order amount, and is idempotent per order.
     */
    private Map<String, Object> enqueueRefund(
            OrderSnapshot snapshot,
            TransitionDecision decision,
            Claimed claimed,
            Map<String, Object> detail) {
        if (decision.target() != OrderState.ABNORMAL_REFUNDING) {
            return Map.of();
        }
        Long actualPaidMinor =
                claimed.paidAmountMinor() != null
                        ? claimed.paidAmountMinor()
                        : snapshot.paidAmountMinor();
        if (actualPaidMinor == null) {
            alerts.raise("ABNORMAL_REFUND_AMOUNT_UNKNOWN", detail);
            return Map.of();
        }

        List<RefundOrderEntity> existing = refunds.findByOrderId(snapshot.id());
        for (RefundOrderEntity refund : existing) {
            if (refund.getItem() == null) {
                return refundOutboxFields(refund);
            }
        }

        RefundOrderEntity refund = new RefundOrderEntity();
        refund.setRefundId(REFUND_ID_PREFIX + snapshot.orderNo());
        refund.setOrder(entityManager.getReference(OrderEntity.class, snapshot.id()));
        refund.setAmountMinor(actualPaidMinor);
        refund.setRefundedQty(0);
        refund.setStatus(RefundStatus.IN_FLIGHT);
        refunds.saveAndFlush(refund);
        detail.put("refundId", refund.getRefundId());
        detail.put("refundAmountMinor", refund.getAmountMinor());
        return refundOutboxFields(refund);
    }

    private static Map<String, Object> refundOutboxFields(RefundOrderEntity refund) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("refundId", refund.getRefundId());
        fields.put("refundType", REFUND_TYPE_ABNORMAL);
        fields.put("refundAmountMinor", refund.getAmountMinor());
        return fields;
    }

    /**
     * Creates the refund aggregate for an item refund and deducts the item's refundable quantity
     * and amount. The FSM guard has already checked the requested quantity and money against the
     * snapshot; the CAS here closes the race with any concurrent mutation.
     */
    private Map<String, Object> initiateItemRefund(
            OrderSnapshot snapshot, TriggerCommand command, Map<String, Object> detail) {
        RefundCommand refundCommand = command.refund();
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
        OrderItemSnapshot item =
                snapshot.items().stream()
                        .filter(candidate -> candidate.id() == itemId)
                        .findFirst()
                        .orElseThrow(
                                () -> new IllegalArgumentException("Unknown order item: " + itemId));

        if (orderItems.casRefund(itemId, qty, amountMinor, item.version()) != 1) {
            throw new RetryablePipelineException(
                    "Refund deduction conflicted for order "
                            + snapshot.orderNo()
                            + " item "
                            + itemId);
        }

        RefundOrderEntity refund = new RefundOrderEntity();
        refund.setRefundId(refundCommand.effectiveRefundId());
        refund.setOrder(entityManager.getReference(OrderEntity.class, snapshot.id()));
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
        detail.putAll(fields);
        return fields;
    }

    /** Marks the callback's refund as settled; the FSM already decided the order target. */
    private void recordRefundSettlement(TriggerCommand command, Map<String, Object> detail) {
        RefundCommand refundCommand = command.refund();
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
            alerts.raise("REFUND_SETTLEMENT_UNKNOWN", detail);
            return;
        }
        refund.setStatus(RefundStatus.REFUND_SUCCESS);
        refund.setSettledAmountMinor(settledAmountMinor);
        refund.setFailureCode(null);
        refunds.saveAndFlush(refund);
        detail.put("refundId", refundId);
        detail.put("refundSettledAmountMinor", settledAmountMinor);
        detail.put("refundStatus", RefundStatus.REFUND_SUCCESS.name());
    }

    /**
     * Records the gateway failure code. A retryable failure leaves the refund in flight; a
     * non-retryable rejection or retry exhaustion marks the refund rejected.
     */
    private void recordRefundFailure(TriggerCommand command, Map<String, Object> detail) {
        RefundCommand refundCommand = command.refund();
        if (refundCommand == null) {
            return;
        }
        String refundId = refundCommand.effectiveRefundId();
        if (refundId == null) {
            return;
        }
        RefundOrderEntity refund = refunds.findByRefundId(refundId).orElse(null);
        if (refund == null) {
            alerts.raise("REFUND_FAILURE_UNKNOWN", detail);
            return;
        }
        String failureCode = refundCommand.failureCode();
        refund.setFailureCode(failureCode);
        if (command.event() == OrderEvent.REFUND_REJECTED
                || command.event() == OrderEvent.REFUND_FAILED_EXHAUSTED) {
            refund.setStatus(RefundStatus.REFUND_REJECTED);
        }
        refunds.saveAndFlush(refund);
        detail.put("refundId", refundId);
        detail.put("failureCode", failureCode);
        detail.put("refundStatus", refund.getStatus().name());
    }

    /**
     * Allocates the actual paid amount across the order items pro-rata.
     *
     * <p>Weights are item totals (unit price times quantity), so discounts and price adjustments
     * are spread proportionally. The {@link AmountAllocator} guarantee means the shares sum exactly
     * to the paid amount. The order lock makes the read-modify-write safe.
     */
    private void allocatePaidAmount(
            OrderSnapshot snapshot, Claimed claimed, Map<String, Object> detail) {
        Long paidAmountMinor = claimed.paidAmountMinor();
        if (paidAmountMinor == null) {
            return;
        }
        List<OrderItemEntity> items = orderItems.findByOrderId(snapshot.id());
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
        detail.put("allocatedPaidAmountMinor", paidAmountMinor);
    }

    private static Map<String, Object> detail(
            TriggerCommand command,
            TransitionDecision decision,
            GatewayObservation observation,
            Claimed claimed) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("orderNo", command.orderNo());
        detail.put("event", command.event().name());
        detail.put("reason", decision.reason());
        if (decision.kind() != null) {
            detail.put("kind", decision.kind().name());
        }
        if (command.actor() != null) {
            detail.put("actor", command.actor());
        }
        if (command.reason() != null) {
            detail.put("operatorReason", command.reason());
        }
        if (observation != null) {
            detail.put("observation", observation.status().name());
        }
        if (claimed.paidAmountMinor() != null) {
            detail.put("paidAmountMinor", claimed.paidAmountMinor());
        }
        if (claimed.channelTxId() != null) {
            detail.put("channelTxId", claimed.channelTxId());
        }
        RefundCommand refund = command.refund();
        if (refund != null) {
            if (refund.effectiveRefundId() != null) {
                detail.put("refundId", refund.effectiveRefundId());
            }
            if (refund.effectiveAmountMinor() != null) {
                detail.put("refundAmountMinor", refund.effectiveAmountMinor());
            }
            if (refund.qty() != null) {
                detail.put("applyQty", refund.qty());
            }
            if (refund.itemId() != null) {
                detail.put("refundItemId", refund.itemId());
            }
            if (refund.resolution() != null) {
                detail.put("manualResolutionOutcome", refund.resolution().name());
            }
            if (refund.failureCode() != null) {
                detail.put("failureCode", refund.failureCode());
            }
        }
        return detail;
    }

    private OrderSnapshot loadSnapshot(String orderNo, boolean forUpdate) {
        OrderEntity entity;
        if (forUpdate) {
            try {
                entity =
                        entityManager
                                .createQuery(
                                        "select o from OrderEntity o where o.orderNo = :orderNo",
                                        OrderEntity.class)
                                .setParameter("orderNo", orderNo)
                                .setLockMode(LockModeType.PESSIMISTIC_WRITE)
                                .getSingleResult();
            } catch (NoResultException ex) {
                throw new IllegalArgumentException("Unknown order: " + orderNo, ex);
            }
        } else {
            entity =
                    orders.findByOrderNo(orderNo)
                            .orElseThrow(
                                    () ->
                                            new IllegalArgumentException(
                                                    "Unknown order: " + orderNo));
        }
        return mapper.toSnapshot(entity);
    }

    private static boolean requiresGatewayObservation(OrderEvent event) {
        return event == OrderEvent.MANUAL_CANCEL
                || event == OrderEvent.EXPIRE
                || event == OrderEvent.STATUS_CHECK;
    }

    static GatewayObservation toDomain(GatewayPaymentObservation observation) {
        Objects.requireNonNull(observation, "gateway observation");
        return new GatewayObservation(
                observation.status(),
                observation.paidAmountMinor(),
                observation.currency(),
                observation.merchantId(),
                observation.orderNo(),
                observation.channelTxId(),
                observation.observedAt());
    }

    /**
     * Registers the after-commit delivery attempt for one newly written outbox row.
     *
     * <p>A rollback skips the callback, and the delayed sweep remains the fallback when delivery
     * fails or the process crashes after commit.
     */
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

    /** Claimed payment facts from a callback payload or a gateway observation. */
    private record Claimed(
            Long paidAmountMinor,
            String currency,
            String merchantId,
            String orderNo,
            String channelTxId) {}

    /** Pre-lock evaluation input and the facts persisted through CAS. */
    private record Evaluation(TransitionContext context, Claimed claimed) {}

    /**
     * Retryable pipeline failure: lock contention or a repeatedly conflicting order row.
     *
     * <p>Callers may retry the trigger; no partial business effect is committed.
     */
    public static final class RetryablePipelineException extends RuntimeException {

        public RetryablePipelineException(String message) {
            super(message);
        }
    }
}

/**
 * Trigger passed to the pipeline by every non-creation entry point.
 *
 * @param event order event to apply
 * @param orderNo merchant order number
 * @param observation gateway observation already taken before the lock, or {@code null} to let the
 *     pipeline fetch one for {@code MANUAL_CANCEL}, {@code EXPIRE}, and {@code STATUS_CHECK}
 * @param payload verified payment callback payload, or {@code null}
 * @param managerOverrideValid whether a valid manager override accompanies the event
 * @param approvalValid whether the required risk or operations approval is recorded
 * @param actor principal or subsystem that triggered the event
 * @param reason operator-supplied reason, or {@code null} when the trigger is automatic
 * @param refund refund-specific fields, or {@code null} for non-refund events
 * @param retryCount delivery attempts already consumed, used by the rule 14c/16f guards
 */
record TriggerCommand(
        OrderEvent event,
        String orderNo,
        GatewayObservation observation,
        PaymentEventPayload payload,
        boolean managerOverrideValid,
        boolean approvalValid,
        String actor,
        String reason,
        RefundCommand refund,
        int retryCount) {

    TriggerCommand {
        Objects.requireNonNull(event, "event");
        if (orderNo == null || orderNo.isBlank()) {
            throw new IllegalArgumentException("orderNo must not be blank");
        }
        if (retryCount < 0) {
            throw new IllegalArgumentException("retryCount must not be negative");
        }
    }

    TriggerCommand(
            OrderEvent event,
            String orderNo,
            GatewayObservation observation,
            PaymentEventPayload payload,
            boolean managerOverrideValid,
            boolean approvalValid,
            String actor,
            String reason) {
        this(
                event,
                orderNo,
                observation,
                payload,
                managerOverrideValid,
                approvalValid,
                actor,
                reason,
                null,
                0);
    }

    TriggerCommand(
            OrderEvent event,
            String orderNo,
            GatewayObservation observation,
            PaymentEventPayload payload,
            boolean managerOverrideValid,
            boolean approvalValid,
            String actor,
            String reason,
            int retryCount) {
        this(
                event,
                orderNo,
                observation,
                payload,
                managerOverrideValid,
                approvalValid,
                actor,
                reason,
                null,
                retryCount);
    }

    TriggerCommand(
            OrderEvent event,
            String orderNo,
            GatewayObservation observation,
            PaymentEventPayload payload,
            boolean managerOverrideValid,
            boolean approvalValid,
            String actor) {
        this(
                event,
                orderNo,
                observation,
                payload,
                managerOverrideValid,
                approvalValid,
                actor,
                null,
                null,
                0);
    }

    /**
     * Builds a trigger for a refund event.
     *
     * @param event refund-related order event
     * @param orderNo merchant order number
     * @param refund refund-specific fields
     * @param approvalValid whether a required approval is recorded
     * @param actor principal or subsystem that triggered the event
     * @param reason operator-supplied reason, or {@code null}
     * @return trigger carrying the refund fields
     */
    static TriggerCommand forRefund(
            OrderEvent event,
            String orderNo,
            RefundCommand refund,
            boolean approvalValid,
            String actor,
            String reason) {
        return forRefund(event, orderNo, refund, approvalValid, actor, reason, 0);
    }

    static TriggerCommand forRefund(
            OrderEvent event,
            String orderNo,
            RefundCommand refund,
            boolean approvalValid,
            String actor,
            String reason,
            int retryCount) {
        return new TriggerCommand(
                event,
                orderNo,
                null,
                null,
                false,
                approvalValid,
                actor,
                reason,
                refund,
                retryCount);
    }
}
