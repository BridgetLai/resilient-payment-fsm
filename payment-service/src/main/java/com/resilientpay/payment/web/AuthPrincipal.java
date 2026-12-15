package com.resilientpay.payment.web;

import com.resilientpay.payment.domain.order.TerminalType;
import com.resilientpay.payment.service.ForbiddenException;
import java.util.Set;

/**
 * Authenticated caller identity derived from a bearer token.
 *
 * <p>Merchant, store, and terminal are the tenant binding; scopes grant endpoint permissions and
 * {@code manager} marks the short-lived manager override identity. Ops and internal callers may
 * leave the store or terminal unset, in which case the service layer treats them as unbound.
 *
 * @param merchantId merchant the credential belongs to
 * @param storeId store the credential is bound to, or {@code null} when unbound
 * @param terminalId POS terminal the credential is bound to, or {@code null} when unbound
 * @param scopes granted permission scopes
 * @param manager whether the credential also carries a valid manager override
 * @param terminalType terminal type bound to the credential, or {@code null}
 */
public record AuthPrincipal(
        String merchantId,
        String storeId,
        String terminalId,
        Set<String> scopes,
        boolean manager,
        TerminalType terminalType) {

    public AuthPrincipal {
        scopes = scopes == null ? Set.of() : Set.copyOf(scopes);
    }

    /**
     * Creates a principal without an explicit terminal type.
     *
     * @param merchantId merchant the credential belongs to
     * @param storeId store the credential is bound to, or {@code null}
     * @param terminalId terminal the credential is bound to, or {@code null}
     * @param scopes granted permission scopes
     * @param manager whether the credential also carries a valid manager override
     */
    public AuthPrincipal(
            String merchantId,
            String storeId,
            String terminalId,
            Set<String> scopes,
            boolean manager) {
        this(merchantId, storeId, terminalId, scopes, manager, null);
    }

    /**
     * Reports whether the principal holds a permission scope.
     *
     * @param scope scope name such as {@code order:read}
     * @return {@code true} when the scope is granted
     */
    public boolean hasScope(String scope) {
        return scopes.contains(scope);
    }

    /**
     * Rejects a request that targets a different store than the credential is bound to.
     *
     * @param requestedStoreId store id from the request, or {@code null}
     * @throws ForbiddenException when both ids are present and differ
     */
    public void requireStore(String requestedStoreId) {
        if (requestedStoreId != null
                && storeId != null
                && !storeId.equals(requestedStoreId)) {
            throw new ForbiddenException("Credential is bound to a different store");
        }
    }

    /**
     * Rejects a request that targets a different terminal than the credential is bound to.
     *
     * @param requestedTerminalId terminal id from the request, or {@code null}
     * @throws ForbiddenException when both ids are present and differ
     */
    public void requireTerminal(String requestedTerminalId) {
        if (requestedTerminalId != null
                && terminalId != null
                && !terminalId.equals(requestedTerminalId)) {
            throw new ForbiddenException("Credential is bound to a different terminal");
        }
    }

    /**
     * Rejects a caller that lacks a required permission scope.
     *
     * @param scope required scope
     * @throws ForbiddenException when the scope is absent
     */
    public void requireScope(String scope) {
        if (!hasScope(scope)) {
            throw new ForbiddenException("Missing required scope: " + scope);
        }
    }
}
