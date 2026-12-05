package com.resilientpay.payment.service;

import com.resilientpay.payment.domain.order.OrderEvent;
import com.resilientpay.payment.persistence.entity.OrderEntity;
import com.resilientpay.payment.persistence.repository.OrderRepository;
import com.resilientpay.payment.web.AuthPrincipal;
import java.util.Objects;
import org.springframework.stereotype.Service;

/**
 * Resolves an order frozen in {@code AMOUNT_MISMATCH} after a recorded risk/operations approval.
 *
 * <p>The transition releases the frozen order into the abnormal-refund path. The approval reference
 * is required evidence; without it the FSM rejects the event.
 */
@Service
public class MismatchResolutionService {

    private final PaymentPipeline pipeline;
    private final OrderRepository orders;

    public MismatchResolutionService(PaymentPipeline pipeline, OrderRepository orders) {
        this.pipeline = Objects.requireNonNull(pipeline, "pipeline");
        this.orders = Objects.requireNonNull(orders, "orders");
    }

    /**
     * Applies the approved mismatch resolution.
     *
     * @param orderNo merchant order number
     * @param approvalRef recorded approval reference
     * @param reason operator reason
     * @param principal operations/risk caller
     * @return resulting order state and decision
     * @throws ForbiddenException when the caller lacks the scope or is outside the tenant
     * @throws OrderNotFoundException when the order does not exist
     */
    public TransitionResult resolve(
            String orderNo, String approvalRef, String reason, AuthPrincipal principal) {
        if (principal == null) {
            throw new ForbiddenException("An authenticated principal is required");
        }
        principal.requireScope("mismatch:resolve");
        OrderEntity order =
                orders.findByOrderNo(orderNo).orElseThrow(() -> new OrderNotFoundException(orderNo));
        if (principal.merchantId() != null
                && !principal.merchantId().equals(order.getMerchantId())) {
            throw new OrderNotFoundException(orderNo);
        }
        if (principal.storeId() != null && !principal.storeId().equals(order.getStoreId())) {
            throw new OrderNotFoundException(orderNo);
        }
        boolean approvalValid = approvalRef != null && !approvalRef.isBlank();
        return pipeline.handle(
                new TriggerCommand(
                        OrderEvent.RESOLVE_MISMATCH,
                        orderNo,
                        null,
                        null,
                        false,
                        approvalValid,
                        actor(principal),
                        reason));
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
