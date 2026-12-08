package com.resilientpay.payment.service;

import com.resilientpay.payment.web.AuthPrincipal;
import java.util.Objects;
import org.springframework.stereotype.Service;

/**
 * Facade for the operator and scheduler order-lifecycle actions.
 *
 * <p>Each method delegates to the service that owns the behaviour, so HTTP controllers and
 * schedulers share one entry point without duplicating authorization or observation handling.
 */
@Service
public class OrderLifecycleService {

    private final ForceCloseService closes;
    private final ExpiryService expiry;
    private final ReconciliationService reconciliation;

    public OrderLifecycleService(
            ForceCloseService closes,
            ExpiryService expiry,
            ReconciliationService reconciliation) {
        this.closes = Objects.requireNonNull(closes, "closes");
        this.expiry = Objects.requireNonNull(expiry, "expiry");
        this.reconciliation = Objects.requireNonNull(reconciliation, "reconciliation");
    }

    /**
     * Applies a cashier manual close.
     *
     * @param orderNo merchant order number
     * @param reason operator-supplied reason
     * @param principal authenticated cashier
     * @return resulting order state
     */
    public TransitionResult cancel(String orderNo, String reason, AuthPrincipal principal) {
        return closes.cancel(orderNo, reason, principal);
    }

    /**
     * Applies a manager force close.
     *
     * @param orderNo merchant order number
     * @param reason operator-supplied reason
     * @param principal authenticated POS principal
     * @param managerToken manager override token, or {@code null} when the principal is a manager
     * @return resulting order state
     */
    public TransitionResult forceClose(
            String orderNo, String reason, AuthPrincipal principal, String managerToken) {
        return closes.forceClose(orderNo, reason, principal, managerToken);
    }

    /**
     * Expires a stale order.
     *
     * @param orderNo merchant order number
     * @return resulting order state
     */
    public TransitionResult expire(String orderNo) {
        return expiry.expire(orderNo);
    }

    /**
     * Reconciles an order with the gateway.
     *
     * @param orderNo merchant order number
     * @return resulting order state
     */
    public TransitionResult statusCheck(String orderNo) {
        return reconciliation.statusCheck(orderNo);
    }
}
