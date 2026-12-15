package com.resilientpay.payment.fsm;

import com.resilientpay.payment.domain.context.ManualResolutionOutcome;
import com.resilientpay.payment.domain.context.TransitionContext;
import com.resilientpay.payment.domain.order.GatewayObservation;
import com.resilientpay.payment.domain.order.ObservationStatus;
import com.resilientpay.payment.domain.order.OrderItemSnapshot;
import com.resilientpay.payment.domain.order.OrderSnapshot;
import com.resilientpay.payment.domain.order.OrderState;
import com.resilientpay.payment.domain.refund.RefundSnapshot;
import com.resilientpay.payment.domain.refund.RefundStatus;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Test-only builder for {@link TransitionContext}.
 *
 * <p>Defaults describe a single-item, CNY 128.00 order in {@code PAYING} whose order number and
 * channel transaction id match a recorded gateway transaction. Chainable methods override only the
 * values a test cares about, keeping the transition matrix tests readable.
 */
final class TransitionContextFixture {

    private static final Instant NOW = Instant.parse("2026-12-03T10:15:00Z");
    private static final long ORDER_ID = 1L;
    private static final long ORDER_AMOUNT_MINOR = 12800L;
    private static final String CURRENCY = "CNY";
    private static final String MERCHANT_ID = "M-1";
    private static final String ORDER_NO = "ORD-1";
    private static final String CHANNEL_TX_ID = "tx-1";
    private static final long ITEM_ID = 501L;
    private static final String SKU = "SKU-1001";
    private static final int ITEM_QTY = 2;
    private static final long UNIT_PRICE_MINOR = 6400L;

    private OrderState state = OrderState.PAYING;
    private long orderId = ORDER_ID;
    private String orderNo = ORDER_NO;
    private String merchantId = MERCHANT_ID;
    private String orderChannelTxId = CHANNEL_TX_ID;
    private long orderAmountMinor = ORDER_AMOUNT_MINOR;
    private Long paidAmountMinor = null;
    private String currency = CURRENCY;
    private String channelTxId = CHANNEL_TX_ID;
    private String storeId = "S001";
    private String terminalId = "T07";
    private String basketId = "B001";
    private boolean needReconcile = false;
    private boolean gatewayClosed = false;
    private Instant paymentTimeoutAt = NOW.plusSeconds(300);
    private Instant payFailedAt = null;

    private long itemId = ITEM_ID;
    private String sku = SKU;
    private int itemQty = ITEM_QTY;
    private long unitPriceMinor = UNIT_PRICE_MINOR;
    private int refundableQty = ITEM_QTY;
    private long refundableAmountMinor = ORDER_AMOUNT_MINOR;
    private long itemVersion = 1L;
    private List<OrderItemSnapshot> items = null;
    private Long refundItemId = null;

    private boolean amountMatch = false;
    private boolean timeoutElapsed = false;
    private boolean managerOverrideValid = true;
    private boolean approvalValid = true;
    private int retryCount = 0;
    private int maxRetryCount = 3;
    private GatewayObservation observation = null;
    private Integer applyQty = null;
    private Long refundAmountMinor = null;
    private String refundId = null;
    private ManualResolutionOutcome manualResolutionOutcome = null;
    private final List<RefundSnapshot> refunds = new ArrayList<>();

    private TransitionContextFixture() {}

    /** Starts a new fixture with the defaults documented on the class. */
    static TransitionContextFixture ctx() {
        return new TransitionContextFixture();
    }

    TransitionContextFixture state(OrderState state) {
        this.state = state;
        return this;
    }

    TransitionContextFixture orderId(long orderId) {
        this.orderId = orderId;
        return this;
    }

    TransitionContextFixture orderNo(String orderNo) {
        this.orderNo = orderNo;
        return this;
    }

    TransitionContextFixture merchantId(String merchantId) {
        this.merchantId = merchantId;
        return this;
    }

    /** Sets the channel transaction id carried by the incoming event. */
    TransitionContextFixture channelTxId(String channelTxId) {
        this.channelTxId = channelTxId;
        return this;
    }

    /** Sets the channel transaction id already recorded on the order. */
    TransitionContextFixture orderChannelTxId(String orderChannelTxId) {
        this.orderChannelTxId = orderChannelTxId;
        return this;
    }

    TransitionContextFixture paidAmount(long paidAmountMinor) {
        this.paidAmountMinor = paidAmountMinor;
        return this;
    }

    TransitionContextFixture currency(String currency) {
        this.currency = currency;
        return this;
    }

    TransitionContextFixture amountMatch(boolean amountMatch) {
        this.amountMatch = amountMatch;
        return this;
    }

    TransitionContextFixture timeoutElapsed(boolean timeoutElapsed) {
        this.timeoutElapsed = timeoutElapsed;
        return this;
    }

    TransitionContextFixture managerOverrideValid(boolean managerOverrideValid) {
        this.managerOverrideValid = managerOverrideValid;
        return this;
    }

    TransitionContextFixture approvalValid(boolean approvalValid) {
        this.approvalValid = approvalValid;
        return this;
    }

    TransitionContextFixture retryCount(int retryCount) {
        this.retryCount = retryCount;
        return this;
    }

    TransitionContextFixture maxRetryCount(int maxRetryCount) {
        this.maxRetryCount = maxRetryCount;
        return this;
    }

    /** Builds a gateway observation with the fixture's merchant, order, and amount identifiers. */
    TransitionContextFixture observation(ObservationStatus status) {
        this.observation = new GatewayObservation(
                status,
                status == ObservationStatus.PAID ? effectivePaidAmount() : null,
                currency,
                merchantId,
                orderNo,
                channelTxId,
                NOW);
        return this;
    }

    TransitionContextFixture observation(GatewayObservation observation) {
        this.observation = observation;
        return this;
    }

    TransitionContextFixture item(OrderItemSnapshot item) {
        this.itemId = item.id();
        this.sku = item.sku();
        this.itemQty = item.qty();
        this.unitPriceMinor = item.unitPriceMinor();
        this.refundableQty = item.refundableQty();
        this.refundableAmountMinor = item.refundableAmountMinor();
        this.itemVersion = item.version();
        return this;
    }

    /** Replaces the single item's refundable quantity and amount. */
    TransitionContextFixture item(int refundableQty, long refundableAmountMinor) {
        this.refundableQty = refundableQty;
        this.refundableAmountMinor = refundableAmountMinor;
        return this;
    }

    TransitionContextFixture refundableQty(int refundableQty) {
        this.refundableQty = refundableQty;
        return this;
    }

    TransitionContextFixture refundableAmount(long refundableAmountMinor) {
        this.refundableAmountMinor = refundableAmountMinor;
        return this;
    }

    /** Replaces the order's items so multi-item refunds can be exercised. */
    TransitionContextFixture items(OrderItemSnapshot... items) {
        this.items = List.of(items);
        return this;
    }

    /** Sets the item an item-refund event targets. */
    TransitionContextFixture refundItemId(Long refundItemId) {
        this.refundItemId = refundItemId;
        return this;
    }

    /** Builds a multi-item fixture item with the given refundable quantity and amount. */
    static OrderItemSnapshot itemSnapshot(long id, int refundableQty, long refundableAmountMinor) {
        return new OrderItemSnapshot(
                id, "SKU-" + id, refundableQty, UNIT_PRICE_MINOR, refundableQty,
                refundableAmountMinor, 1L);
    }

    TransitionContextFixture applyQty(int applyQty) {
        this.applyQty = applyQty;
        return this;
    }

    TransitionContextFixture refundAmount(long refundAmountMinor) {
        this.refundAmountMinor = refundAmountMinor;
        return this;
    }

    /** Sets the gateway refund identifier carried by a refund callback. */
    TransitionContextFixture refundId(String refundId) {
        this.refundId = refundId;
        return this;
    }

    /** Sets the operator outcome for a manual refund resolution event. */
    TransitionContextFixture manualResolution(ManualResolutionOutcome outcome) {
        this.manualResolutionOutcome = outcome;
        return this;
    }

    /**
     * Registers the in-flight refund that the incoming success callback settles at {@code
     * amountMinor}, and pins the callback's refund id and settled amount.
     */
    TransitionContextFixture settledRefund(long amountMinor) {
        String id = addRefund(amountMinor, RefundStatus.IN_FLIGHT);
        this.refundId = id;
        this.refundAmountMinor = amountMinor;
        return this;
    }

    /** Records a refund that already settled before the current event. */
    TransitionContextFixture priorSettledRefund(long amountMinor) {
        addRefund(amountMinor, RefundStatus.REFUND_SUCCESS);
        return this;
    }

    /** Records an unrelated refund that is still in flight. */
    TransitionContextFixture otherInFlightRefund(long amountMinor) {
        addRefund(amountMinor, RefundStatus.IN_FLIGHT);
        return this;
    }

    private String addRefund(long amountMinor, RefundStatus status) {
        String refundId = "RF-" + (refunds.size() + 1);
        refunds.add(new RefundSnapshot(
                refunds.size() + 1L,
                refundId,
                orderId,
                null,
                amountMinor,
                0,
                status,
                null,
                1L));
        return refundId;
    }

    TransitionContext build() {
        List<OrderItemSnapshot> effectiveItems = items != null
                ? List.copyOf(items)
                : List.of(new OrderItemSnapshot(
                        itemId, sku, itemQty, unitPriceMinor, refundableQty,
                        refundableAmountMinor, itemVersion));
        Long effectiveRefundItemId = refundItemId != null
                ? refundItemId
                : defaultRefundItemId(effectiveItems);
        List<RefundSnapshot> effectiveRefunds = List.copyOf(refunds);
        OrderSnapshot order = new OrderSnapshot(
                orderId,
                orderNo,
                merchantId,
                "default",
                storeId,
                terminalId,
                basketId,
                currency,
                orderAmountMinor,
                paidAmountMinor,
                orderChannelTxId,
                state,
                1L,
                needReconcile,
                gatewayClosed,
                paymentTimeoutAt,
                payFailedAt,
                effectiveItems,
                effectiveRefunds,
                merchantId,
                com.resilientpay.payment.domain.order.TerminalType.POS,
                com.resilientpay.payment.domain.order.OrderLineMode.SKU_LINES,
                null);
        return new TransitionContext(
                order,
                effectiveRefunds,
                observation,
                paidAmountMinor,
                currency,
                merchantId,
                orderNo,
                channelTxId,
                amountMatch,
                timeoutElapsed,
                managerOverrideValid,
                approvalValid,
                retryCount,
                maxRetryCount,
                applyQty,
                refundAmountMinor,
                effectiveRefundItemId,
                refundId,
                manualResolutionOutcome,
                NOW);
    }

    /** Defaults an item-refund context to the only item so single-item tests stay terse. */
    private Long defaultRefundItemId(List<OrderItemSnapshot> items) {
        if (applyQty == null || items.size() != 1) {
            return null;
        }
        return items.get(0).id();
    }

    private long effectivePaidAmount() {
        return paidAmountMinor != null ? paidAmountMinor : orderAmountMinor;
    }
}
