package com.resilientpay.payment.service;

import com.resilientpay.payment.fsm.ActionType;
import com.resilientpay.payment.persistence.repository.OrderRepository;
import java.util.Objects;
import org.springframework.stereotype.Component;

/** Inventory release handler. */
@Component
final class ReleaseInventoryHandler implements ActionHandler {

    private final InventoryService inventory;

    ReleaseInventoryHandler(InventoryService inventory) {
        this.inventory = Objects.requireNonNull(inventory, "inventory");
    }

    @Override
    public ActionType type() {
        return ActionType.RELEASE_INVENTORY;
    }

    @Override
    public void execute(ActionContext context) {
        inventory.release(context.order().id());
        context.detail().put("inventory", "RELEASED");
    }
}

/** Inventory consume handler. */
@Component
final class ConsumeInventoryHandler implements ActionHandler {

    private final InventoryService inventory;

    ConsumeInventoryHandler(InventoryService inventory) {
        this.inventory = Objects.requireNonNull(inventory, "inventory");
    }

    @Override
    public ActionType type() {
        return ActionType.CONSUME_INVENTORY;
    }

    @Override
    public void execute(ActionContext context) {
        inventory.consume(context.order().id());
        context.detail().put("inventory", "CONSUMED");
    }
}

/** Refund outbox handler. */
@Component
final class EnqueueRefundHandler implements ActionHandler {

    private final PaymentActionExecutor executor;

    EnqueueRefundHandler(PaymentActionExecutor executor) {
        this.executor = Objects.requireNonNull(executor, "executor");
    }

    @Override
    public ActionType type() {
        return ActionType.ENQUEUE_REFUND;
    }

    @Override
    public void execute(ActionContext context) {
        executor.enqueueRefund(context);
    }
}

/** Status-check outbox handler. */
@Component
final class EnqueueStatusCheckHandler implements ActionHandler {

    private final PaymentActionExecutor executor;

    EnqueueStatusCheckHandler(PaymentActionExecutor executor) {
        this.executor = Objects.requireNonNull(executor, "executor");
    }

    @Override
    public ActionType type() {
        return ActionType.ENQUEUE_STATUS_CHECK;
    }

    @Override
    public void execute(ActionContext context) {
        executor.enqueueStatusCheck(context);
    }
}

/** Close-order outbox handler. */
@Component
final class EnqueueCloseOrderHandler implements ActionHandler {

    private final PaymentActionExecutor executor;

    EnqueueCloseOrderHandler(PaymentActionExecutor executor) {
        this.executor = Objects.requireNonNull(executor, "executor");
    }

    @Override
    public ActionType type() {
        return ActionType.ENQUEUE_CLOSE_ORDER;
    }

    @Override
    public void execute(ActionContext context) {
        executor.enqueueCloseOrder(context);
    }
}

/** Alert handler. */
@Component
final class RaiseAlertHandler implements ActionHandler {

    private final AlertSink alerts;

    RaiseAlertHandler(AlertSink alerts) {
        this.alerts = Objects.requireNonNull(alerts, "alerts");
    }

    @Override
    public ActionType type() {
        return ActionType.RAISE_ALERT;
    }

    @Override
    public void execute(ActionContext context) {
        alerts.raise(context.decision().reason(), context.detail());
        context.detail().put("alert", true);
        context.detail().put("alertReason", context.decision().reason());
    }
}

/** Paid-amount allocation handler. */
@Component
final class AllocatePaidAmountHandler implements ActionHandler {

    private final PaymentActionExecutor executor;

    AllocatePaidAmountHandler(PaymentActionExecutor executor) {
        this.executor = Objects.requireNonNull(executor, "executor");
    }

    @Override
    public ActionType type() {
        return ActionType.ALLOCATE_PAID_AMOUNT;
    }

    @Override
    public void execute(ActionContext context) {
        executor.allocatePaidAmount(context);
    }
}

/** Reconciliation-flag clear handler. */
@Component
final class ClearReconcileHandler implements ActionHandler {

    private final OrderRepository orders;

    ClearReconcileHandler(OrderRepository orders) {
        this.orders = Objects.requireNonNull(orders, "orders");
    }

    @Override
    public ActionType type() {
        return ActionType.CLEAR_RECONCILE;
    }

    @Override
    public void execute(ActionContext context) {
        orders.clearNeedReconcile(context.order().id());
        context.detail().put("needReconcile", "CLEARED");
    }
}

/** Reconciliation-flag set handler. */
@Component
final class SetReconcileHandler implements ActionHandler {

    private final OrderRepository orders;

    SetReconcileHandler(OrderRepository orders) {
        this.orders = Objects.requireNonNull(orders, "orders");
    }

    @Override
    public ActionType type() {
        return ActionType.SET_RECONCILE;
    }

    @Override
    public void execute(ActionContext context) {
        orders.setNeedReconcile(context.order().id());
        context.detail().put("needReconcile", "SET");
    }
}

/** Audit marker handler; the audit row is written after all actions. */
@Component
final class AuditActionHandler implements ActionHandler {

    @Override
    public ActionType type() {
        return ActionType.AUDIT;
    }

    @Override
    public void execute(ActionContext context) {
        // Written by completeMove/completeSameState after all actions run.
    }
}

/** Read-cache refresh handler; the read cache is outside this reference slice. */
@Component
final class RefreshReadCacheHandler implements ActionHandler {

    @Override
    public ActionType type() {
        return ActionType.REFRESH_READ_CACHE;
    }

    @Override
    public void execute(ActionContext context) {
        // No read cache in this reference slice.
    }
}

/** Refund settlement handler. */
@Component
final class RecordRefundSettlementHandler implements ActionHandler {

    private final PaymentActionExecutor executor;

    RecordRefundSettlementHandler(PaymentActionExecutor executor) {
        this.executor = Objects.requireNonNull(executor, "executor");
    }

    @Override
    public ActionType type() {
        return ActionType.RECORD_REFUND_SETTLEMENT;
    }

    @Override
    public void execute(ActionContext context) {
        executor.recordRefundSettlement(context);
    }
}

/** Refund failure handler. */
@Component
final class RecordRefundFailureHandler implements ActionHandler {

    private final PaymentActionExecutor executor;

    RecordRefundFailureHandler(PaymentActionExecutor executor) {
        this.executor = Objects.requireNonNull(executor, "executor");
    }

    @Override
    public ActionType type() {
        return ActionType.RECORD_REFUND_FAILURE;
    }

    @Override
    public void execute(ActionContext context) {
        executor.recordRefundFailure(context);
    }
}
