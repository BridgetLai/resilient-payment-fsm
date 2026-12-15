package com.resilientpay.payment.web.dto;

import com.resilientpay.payment.domain.context.ManualResolutionOutcome;
import com.resilientpay.payment.domain.order.OrderItemSnapshot;
import com.resilientpay.payment.domain.order.OrderLineMode;
import com.resilientpay.payment.domain.order.OrderSnapshot;
import com.resilientpay.payment.domain.order.OrderState;
import com.resilientpay.payment.domain.order.TerminalType;
import com.resilientpay.payment.domain.refund.RefundSnapshot;
import com.resilientpay.payment.domain.refund.RefundStatus;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;

/** Request and response records for the POS and order-query endpoints. */
public final class PosDtos {

    private PosDtos() {}

    /** Money as an ISO currency and a minor-unit amount. */
    public record MoneyDto(String currency, long amountMinor) {}

    /** One requested order line. Prices are resolved by the server. */
    public record OrderItemRequest(
            @NotBlank @Size(max = 64) String sku,
            @Min(1) @Max(999) int qty) {}

    /** Create-order request. */
    public record CreateOrderRequest(
            @NotBlank @Pattern(regexp = "[A-Za-z0-9_-]{1,64}") String orderNo,
            @Size(max = 64) String storeId,
            @Size(max = 64) String terminalId,
            @Size(max = 64) String basketId,
            @NotBlank @Pattern(regexp = "CNY") String currency,
            @Size(max = 32) String channel,
            TerminalType terminalType,
            OrderLineMode orderLineMode,
            @Min(1) Long amountMinor,
            @Size(max = 255) String description,
            @Size(max = 100) List<@Valid OrderItemRequest> items) {}

    /** Payment code details returned only while the order is still paying. */
    public record PaymentInfo(String channelTxId, String qrCode, Instant expiresAt) {}

    /** Create-order response. */
    public record CreateOrderResponse(
            String orderNo,
            OrderState status,
            MoneyDto amount,
            PaymentInfo payment,
            long version,
            boolean duplicate,
            TerminalType terminalType,
            OrderLineMode orderLineMode) {}

    /** One item view with its remaining refundable balance. */
    public record OrderItemView(
            String itemId, String sku, int qty, int refundableQty, MoneyDto refundableAmount) {}

    /** One refund view. */
    public record RefundView(String refundId, RefundStatus status, MoneyDto amount) {}

    /** Full order snapshot response. */
    public record OrderResponse(
            String orderNo,
            String channel,
            String storeId,
            String terminalId,
            OrderState status,
            MoneyDto amount,
            MoneyDto paidAmount,
            String channelTxId,
            boolean needReconcile,
            boolean gatewayClosed,
            long version,
            List<OrderItemView> items,
            List<RefundView> refunds,
            Instant updatedAt,
            TerminalType terminalType,
            OrderLineMode orderLineMode) {

        /** Projects an order snapshot into the HTTP response shape. */
        public static OrderResponse from(OrderSnapshot order) {
            List<OrderItemView> items =
                    order.items().stream().map(item -> itemView(order, item)).toList();
            List<RefundView> refundViews =
                    order.refunds().stream().map(refund -> refundView(order, refund)).toList();
            return new OrderResponse(
                    order.orderNo(),
                    order.channel(),
                    order.storeId(),
                    order.terminalId(),
                    order.status(),
                    new MoneyDto(order.currency(), order.orderAmountMinor()),
                    order.paidAmountMinor() == null
                            ? null
                            : new MoneyDto(order.currency(), order.paidAmountMinor()),
                    order.channelTxId(),
                    order.needReconcile(),
                    order.gatewayClosed(),
                    order.version(),
                    items,
                    refundViews,
                    null,
                    order.terminalType(),
                    order.orderLineMode());
        }

        private static OrderItemView itemView(OrderSnapshot order, OrderItemSnapshot item) {
            return new OrderItemView(
                    Long.toString(item.id()),
                    item.sku(),
                    item.qty(),
                    item.refundableQty(),
                    new MoneyDto(order.currency(), item.refundableAmountMinor()));
        }

        private static RefundView refundView(OrderSnapshot order, RefundSnapshot refund) {
            return new RefundView(
                    refund.refundId(),
                    refund.status(),
                    new MoneyDto(order.currency(), refund.amountMinor()));
        }
    }

    /** Cashier manual-close request. */
    public record CancelRequest(@NotBlank @Size(max = 200) String reason) {}

    /** Manager force-close request. */
    public record ForceCloseRequest(@NotBlank @Size(max = 200) String reason) {}

    /** Item-refund request. The client never sends an amount. */
    public record RefundRequest(
            @NotNull @Min(1) Integer qty,
            @NotBlank @Size(max = 200) String reason,
            boolean force) {}

    /** Item-refund response. Delivery, not settlement, has been requested. */
    public record RefundResponse(
            String refundId,
            String status,
            MoneyDto amount,
            OrderState orderStatus,
            boolean duplicate) {}

    /** Operations mismatch-resolution request. */
    public record ResolveMismatchRequest(
            @NotBlank @Size(max = 64) String approvalRef,
            @NotBlank @Size(max = 200) String reason) {}

    /** Finance/operations manual-refund resolution request. */
    public record ManualRefundResolutionRequest(
            @NotNull ManualResolutionOutcome outcome,
            @NotBlank @Size(max = 500) String note,
            MoneyDto writeOffAmount) {}
}
