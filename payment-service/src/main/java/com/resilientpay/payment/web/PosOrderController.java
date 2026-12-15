package com.resilientpay.payment.web;

import com.resilientpay.payment.domain.order.OrderSnapshot;
import com.resilientpay.payment.domain.order.TerminalType;
import com.resilientpay.payment.domain.refund.RefundSnapshot;
import com.resilientpay.payment.domain.refund.RefundStatus;
import com.resilientpay.payment.service.ForbiddenException;
import com.resilientpay.payment.service.ItemCommand;
import com.resilientpay.payment.service.MismatchResolutionService;
import com.resilientpay.payment.service.OrderCommand;
import com.resilientpay.payment.service.OrderCreationResult;
import com.resilientpay.payment.service.OrderLifecycleService;
import com.resilientpay.payment.service.OrderQueryService;
import com.resilientpay.payment.service.OrderService;
import com.resilientpay.payment.service.RefundService;
import com.resilientpay.payment.web.dto.PosDtos.CancelRequest;
import com.resilientpay.payment.web.dto.PosDtos.CreateOrderRequest;
import com.resilientpay.payment.web.dto.PosDtos.CreateOrderResponse;
import com.resilientpay.payment.web.dto.PosDtos.ForceCloseRequest;
import com.resilientpay.payment.web.dto.PosDtos.ManualRefundResolutionRequest;
import com.resilientpay.payment.web.dto.PosDtos.MoneyDto;
import com.resilientpay.payment.web.dto.PosDtos.OrderResponse;
import com.resilientpay.payment.web.dto.PosDtos.PaymentInfo;
import com.resilientpay.payment.web.dto.PosDtos.RefundRequest;
import com.resilientpay.payment.web.dto.PosDtos.RefundResponse;
import com.resilientpay.payment.web.dto.PosDtos.ResolveMismatchRequest;
import jakarta.validation.Valid;
import java.util.List;
import java.util.Objects;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** POS order lifecycle, refund, and resolution endpoints. */
@RestController
@RequestMapping("/api/v1/pos/orders")
public class PosOrderController {

    private static final String SCOPE_CREATE = "order:create";
    private static final String SCOPE_CANCEL = "order:cancel";
    private static final String SCOPE_REFUND_CREATE = "refund:create";
    private static final String SCOPE_REFUND_RESOLVE = "refund:resolve";
    private static final String SCOPE_MISMATCH_RESOLVE = "mismatch:resolve";

    private final OrderService orders;
    private final OrderQueryService queries;
    private final OrderLifecycleService lifecycle;
    private final RefundService refunds;
    private final MismatchResolutionService mismatch;

    public PosOrderController(
            OrderService orders,
            OrderQueryService queries,
            OrderLifecycleService lifecycle,
            RefundService refunds,
            MismatchResolutionService mismatch) {
        this.orders = Objects.requireNonNull(orders, "orders");
        this.queries = Objects.requireNonNull(queries, "queries");
        this.lifecycle = Objects.requireNonNull(lifecycle, "lifecycle");
        this.refunds = Objects.requireNonNull(refunds, "refunds");
        this.mismatch = Objects.requireNonNull(mismatch, "mismatch");
    }

    @PostMapping
    public ResponseEntity<CreateOrderResponse> create(
            @Valid @RequestBody CreateOrderRequest body,
            @RequestAttribute(AuthInterceptor.PRINCIPAL_ATTRIBUTE) AuthPrincipal principal) {
        principal.requireScope(SCOPE_CREATE);
        principal.requireStore(body.storeId());
        principal.requireTerminal(body.terminalId());
        TerminalType credentialType = principal.terminalType();
        TerminalType requestedType = body.terminalType();
        if (credentialType != null
                && requestedType != null
                && credentialType != requestedType) {
            throw new ForbiddenException("Terminal type does not match the credential");
        }
        TerminalType effectiveType = credentialType != null ? credentialType : requestedType;
        OrderCreationResult result =
                orders.createWithDetails(
                        new OrderCommand(
                                body.orderNo(),
                                principal.merchantId(),
                                body.storeId(),
                                body.terminalId(),
                                body.basketId(),
                                body.currency(),
                                effectiveType,
                                body.orderLineMode(),
                                body.amountMinor(),
                                body.description(),
                                body.items() == null
                                        ? List.of()
                                        : body.items().stream()
                                                .map(item -> new ItemCommand(item.sku(), item.qty()))
                                                .toList(),
                                actor(principal),
                                body.channel()));
        OrderSnapshot order = result.order();
        PaymentInfo payment =
                result.qrCode() == null
                        ? null
                        : new PaymentInfo(
                                order.channelTxId(), result.qrCode(), result.paymentExpiresAt());
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(
                        new CreateOrderResponse(
                                order.orderNo(),
                                order.status(),
                                money(order.currency(), order.orderAmountMinor()),
                                payment,
                                order.version(),
                                result.duplicate(),
                                order.terminalType(),
                                order.orderLineMode()));
    }

    @PostMapping("/{orderNo}/cancel")
    public OrderResponse cancel(
            @PathVariable String orderNo,
            @Valid @RequestBody CancelRequest body,
            @RequestAttribute(AuthInterceptor.PRINCIPAL_ATTRIBUTE) AuthPrincipal principal) {
        principal.requireScope(SCOPE_CANCEL);
        lifecycle.cancel(orderNo, body.reason(), principal).requireAccepted();
        return OrderResponse.from(queries.get(orderNo, principal));
    }

    @PostMapping("/{orderNo}/force-close")
    public OrderResponse forceClose(
            @PathVariable String orderNo,
            @Valid @RequestBody ForceCloseRequest body,
            @RequestAttribute(AuthInterceptor.PRINCIPAL_ATTRIBUTE) AuthPrincipal principal) {
        if (!principal.manager()) {
            throw new ForbiddenException("A valid manager override is required");
        }
        lifecycle.forceClose(orderNo, body.reason(), principal, null).requireAccepted();
        return OrderResponse.from(queries.get(orderNo, principal));
    }

    @PostMapping("/{orderNo}/items/{itemId}/refunds")
    public ResponseEntity<RefundResponse> refund(
            @PathVariable String orderNo,
            @PathVariable long itemId,
            @Valid @RequestBody RefundRequest body,
            @RequestAttribute(AuthInterceptor.PRINCIPAL_ATTRIBUTE) AuthPrincipal principal) {
        principal.requireScope(SCOPE_REFUND_CREATE);
        if (body.force() && !principal.manager()) {
            throw new ForbiddenException("A valid manager override is required");
        }
        RefundSnapshot refund =
                refunds.initiateItemRefund(
                        orderNo, itemId, body.qty(), body.force(), principal);
        OrderSnapshot order = queries.get(orderNo, principal);
        String status =
                refund.status() == RefundStatus.IN_FLIGHT
                        ? "REFUNDING"
                        : refund.status().name();
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .body(
                        new RefundResponse(
                                refund.refundId(),
                                status,
                                money(order.currency(), refund.amountMinor()),
                                order.status(),
                                false));
    }

    @PostMapping("/{orderNo}/resolve-mismatch")
    public OrderResponse resolveMismatch(
            @PathVariable String orderNo,
            @Valid @RequestBody ResolveMismatchRequest body,
            @RequestAttribute(AuthInterceptor.PRINCIPAL_ATTRIBUTE) AuthPrincipal principal) {
        principal.requireScope(SCOPE_MISMATCH_RESOLVE);
        mismatch.resolve(orderNo, body.approvalRef(), body.reason(), principal).requireAccepted();
        return OrderResponse.from(queries.get(orderNo, principal));
    }

    @PostMapping("/{orderNo}/manual-refund-resolution")
    public OrderResponse manualRefundResolution(
            @PathVariable String orderNo,
            @Valid @RequestBody ManualRefundResolutionRequest body,
            @RequestAttribute(AuthInterceptor.PRINCIPAL_ATTRIBUTE) AuthPrincipal principal) {
        principal.requireScope(SCOPE_REFUND_RESOLVE);
        Long writeOffAmountMinor =
                body.writeOffAmount() == null ? null : body.writeOffAmount().amountMinor();
        refunds
                .manualResolve(
                        orderNo, body.outcome(), body.note(), writeOffAmountMinor, principal)
                .requireAccepted();
        return OrderResponse.from(queries.get(orderNo, principal));
    }

    private static MoneyDto money(String currency, long amountMinor) {
        return new MoneyDto(currency, amountMinor);
    }

    private static String actor(AuthPrincipal principal) {
        if (principal.terminalId() != null) {
            return principal.terminalId();
        }
        if (principal.storeId() != null) {
            return principal.storeId();
        }
        if (principal.merchantId() != null) {
            return principal.merchantId();
        }
        return "operator";
    }
}
