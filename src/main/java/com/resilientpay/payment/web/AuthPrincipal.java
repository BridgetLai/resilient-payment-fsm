package com.resilientpay.payment.web;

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
 */
public record AuthPrincipal(
        String merchantId,
        String storeId,
        String terminalId,
        Set<String> scopes,
        boolean manager) {

    public AuthPrincipal {
        scopes = scopes == null ? Set.of() : Set.copyOf(scopes);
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
}
