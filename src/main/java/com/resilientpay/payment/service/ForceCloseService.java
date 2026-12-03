package com.resilientpay.payment.service;

import com.resilientpay.payment.config.SecurityProperties;
import com.resilientpay.payment.domain.order.OrderEvent;
import com.resilientpay.payment.fsm.TransitionKind;
import com.resilientpay.payment.persistence.entity.OrderEntity;
import com.resilientpay.payment.persistence.repository.OrderRepository;
import com.resilientpay.payment.web.AuthPrincipal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Objects;
import org.springframework.stereotype.Service;

/**
 * Handles the two operator-initiated close paths: cashier cancellation and manager force close.
 *
 * <p>A cashier cancellation first asks the gateway whether the payment is still unpaid. Only a
 * confirmed unpaid or closed observation moves the order to {@code CLOSED}; an unreachable gateway
 * leaves the order untouched and raises a retryable {@link GatewayUnavailableException}. A manager
 * force close deliberately bypasses the gateway, releases the local hold, marks the order for
 * reconciliation, and lets the outbox run the system cleanup close and status check.
 */
@Service
public class ForceCloseService {

    private final PaymentPipeline pipeline;
    private final OrderRepository orders;
    private final SecurityProperties securityProperties;

    public ForceCloseService(
            PaymentPipeline pipeline,
            OrderRepository orders,
            SecurityProperties securityProperties) {
        this.pipeline = Objects.requireNonNull(pipeline, "pipeline");
        this.orders = Objects.requireNonNull(orders, "orders");
        this.securityProperties = Objects.requireNonNull(securityProperties, "securityProperties");
    }

    /**
     * Applies a cashier manual close after a gateway observation.
     *
     * @param orderNo merchant order number
     * @param reason operator-supplied reason, recorded in the audit detail
     * @param principal authenticated cashier
     * @return resulting order state
     * @throws ForbiddenException when the caller is not allowed to see or close the order
     * @throws GatewayUnavailableException when the gateway cannot confirm the order is unpaid
     */
    public TransitionResult cancel(String orderNo, String reason, AuthPrincipal principal) {
        OrderEntity order = requireOrder(orderNo);
        requireVisible(order, principal);
        TransitionResult result =
                pipeline.handle(
                        new TriggerCommand(
                                OrderEvent.MANUAL_CANCEL,
                                orderNo,
                                null,
                                null,
                                false,
                                false,
                                actor(principal),
                                reason));
        if (result.decision().kind() == TransitionKind.RETRYABLE) {
            throw new GatewayUnavailableException(
                    "Gateway could not confirm cancellation for " + orderNo);
        }
        return result;
    }

    /**
     * Applies a manager force close without calling the gateway.
     *
     * @param orderNo merchant order number
     * @param reason operator-supplied reason, recorded in the audit detail
     * @param principal authenticated POS principal
     * @param managerToken manager override token, or {@code null} when the principal is a manager
     * @return resulting order state
     * @throws ForbiddenException when the caller, store, or manager override is not valid
     */
    public TransitionResult forceClose(
            String orderNo, String reason, AuthPrincipal principal, String managerToken) {
        OrderEntity order = requireOrder(orderNo);
        requireVisible(order, principal);
        requireManager(principal, managerToken);
        return pipeline.handle(
                new TriggerCommand(
                        OrderEvent.FORCE_CLOSE,
                        orderNo,
                        null,
                        null,
                        true,
                        false,
                        actor(principal),
                        reason));
    }

    private OrderEntity requireOrder(String orderNo) {
        return orders.findByOrderNo(orderNo).orElseThrow(() -> new OrderNotFoundException(orderNo));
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

    private void requireManager(AuthPrincipal principal, String managerToken) {
        boolean managerPrincipal = principal != null && principal.manager();
        if (managerPrincipal) {
            return;
        }
        String configured = securityProperties.getManagerToken();
        boolean tokenValid =
                managerToken != null
                        && !managerToken.isBlank()
                        && configured != null
                        && !configured.isBlank()
                        && MessageDigest.isEqual(
                                configured.getBytes(StandardCharsets.UTF_8),
                                managerToken.getBytes(StandardCharsets.UTF_8));
        if (!tokenValid) {
            throw new ForbiddenException("A valid manager override is required");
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
        return "pos";
    }
}
