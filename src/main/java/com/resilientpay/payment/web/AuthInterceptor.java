package com.resilientpay.payment.web;

import com.resilientpay.payment.service.ForbiddenException;
import com.resilientpay.payment.service.UnauthorizedException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Objects;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * Resolves the caller credential and stores the authenticated principal on the request.
 *
 * <p>Webhook paths are left to signature verification. Internal paths require the internal token;
 * every other {@code /api/v1} path requires a POS or operations bearer token. A manager override
 * header is validated here and upgrades the same POS principal.
 */
@Component
public class AuthInterceptor implements HandlerInterceptor {

    /** Request attribute holding the authenticated {@link AuthPrincipal}. */
    public static final String PRINCIPAL_ATTRIBUTE = "authPrincipal";

    private static final String WEBHOOK_PREFIX = "/api/v1/webhooks/";
    private static final String INTERNAL_PREFIX = "/api/v1/internal/";
    private static final String BEARER_PREFIX = "Bearer ";
    private static final String INTERNAL_TOKEN_HEADER = "X-Internal-Token";
    private static final String MANAGER_OVERRIDE_HEADER = "X-Manager-Override";

    private final TokenService tokens;

    public AuthInterceptor(TokenService tokens) {
        this.tokens = Objects.requireNonNull(tokens, "tokens");
    }

    @Override
    public boolean preHandle(
            HttpServletRequest request, HttpServletResponse response, Object handler) {
        String path = request.getRequestURI();
        if (path.startsWith(WEBHOOK_PREFIX)) {
            return true;
        }
        if (path.startsWith(INTERNAL_PREFIX)) {
            if (tokens.validateInternal(request.getHeader(INTERNAL_TOKEN_HEADER))) {
                request.setAttribute(
                        PRINCIPAL_ATTRIBUTE,
                        new AuthPrincipal(
                                null, null, null, TokenService.INTERNAL_SCOPES, false));
                return true;
            }
            String internalAuthorization = request.getHeader("Authorization");
            if (internalAuthorization != null
                    && internalAuthorization.startsWith(BEARER_PREFIX)) {
                AuthPrincipal ops =
                        tokens.parseOps(
                                internalAuthorization.substring(BEARER_PREFIX.length()).trim());
                request.setAttribute(PRINCIPAL_ATTRIBUTE, ops);
                return true;
            }
            throw new UnauthorizedException("A valid internal token is required");
        }

        String authorization = request.getHeader("Authorization");
        if (authorization == null || !authorization.startsWith(BEARER_PREFIX)) {
            throw new UnauthorizedException("A bearer token is required");
        }
        String bearer = authorization.substring(BEARER_PREFIX.length()).trim();
        AuthPrincipal principal;
        if (bearer.startsWith("pos-")) {
            principal = tokens.parsePos(bearer);
        } else if (bearer.startsWith("ops-")) {
            principal = tokens.parseOps(bearer);
        } else {
            throw new UnauthorizedException("Unsupported bearer token");
        }

        String managerOverride = request.getHeader(MANAGER_OVERRIDE_HEADER);
        if (managerOverride != null && !managerOverride.isBlank()) {
            if (!tokens.validateManager(managerOverride, principal)) {
                throw new ForbiddenException("A valid manager override is required");
            }
            principal =
                    new AuthPrincipal(
                            principal.merchantId(),
                            principal.storeId(),
                            principal.terminalId(),
                            principal.scopes(),
                            true);
        }

        request.setAttribute(PRINCIPAL_ATTRIBUTE, principal);
        return true;
    }
}
