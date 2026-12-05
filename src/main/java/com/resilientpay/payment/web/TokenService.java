package com.resilientpay.payment.web;

import com.resilientpay.payment.config.SecurityProperties;
import com.resilientpay.payment.service.UnauthorizedException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Objects;
import java.util.Set;
import org.springframework.stereotype.Service;

/**
 * Parses the bearer and internal credentials used by the HTTP API.
 *
 * <p>POS tokens carry the store and terminal binding, ops tokens carry a merchant and operations
 * scopes, and the internal service token is a shared secret. Manager and internal tokens are
 * compared in constant time.
 */
@Service
public class TokenService {

    /** Scopes granted to every POS terminal token. */
    public static final Set<String> POS_SCOPES =
            Set.of("order:create", "order:read", "order:cancel", "refund:create");

    /** Scopes granted to an operations token. */
    public static final Set<String> OPS_SCOPES =
            Set.of(
                    "mismatch:resolve",
                    "webhook:replay",
                    "inventory:read",
                    "refund:resolve",
                    "refund:force");

    /** Scopes granted to the internal service token. */
    public static final Set<String> INTERNAL_SCOPES = Set.of("internal");

    private static final String POS_PREFIX = "pos-";
    private static final String OPS_PREFIX = "ops-";

    private final SecurityProperties properties;

    public TokenService(SecurityProperties properties) {
        this.properties = Objects.requireNonNull(properties, "properties");
    }

    /**
     * Parses a POS bearer token of the form {@code pos-{storeId}-{terminalId}}.
     *
     * @param bearer token without the {@code Bearer } prefix
     * @return bound POS principal
     * @throws UnauthorizedException when the token is malformed
     */
    public AuthPrincipal parsePos(String bearer) {
        if (bearer == null || !bearer.startsWith(POS_PREFIX)) {
            throw new UnauthorizedException("A POS bearer token is required");
        }
        String rest = bearer.substring(POS_PREFIX.length());
        int separator = rest.indexOf('-');
        if (separator <= 0 || separator == rest.length() - 1) {
            throw new UnauthorizedException("POS token must be pos-{storeId}-{terminalId}");
        }
        String storeId = rest.substring(0, separator);
        String terminalId = rest.substring(separator + 1);
        return new AuthPrincipal(null, storeId, terminalId, POS_SCOPES, false);
    }

    /**
     * Parses an operations bearer token of the form {@code ops-{merchantId}}.
     *
     * @param bearer token without the {@code Bearer } prefix
     * @return operations principal
     * @throws UnauthorizedException when the token is malformed
     */
    public AuthPrincipal parseOps(String bearer) {
        if (bearer == null || !bearer.startsWith(OPS_PREFIX)) {
            throw new UnauthorizedException("An operations bearer token is required");
        }
        String merchantId = bearer.substring(OPS_PREFIX.length());
        if (merchantId.isBlank()) {
            throw new UnauthorizedException("Operations token must be ops-{merchantId}");
        }
        return new AuthPrincipal(merchantId, null, null, OPS_SCOPES, false);
    }

    /**
     * Reports whether a manager override token is valid for a POS principal.
     *
     * @param token manager override header value
     * @param pos authenticated POS principal
     * @return {@code true} when the configured manager token matches
     */
    public boolean validateManager(String token, AuthPrincipal pos) {
        return pos != null && constantTimeEquals(properties.getManagerToken(), token);
    }

    /**
     * Reports whether an internal service token is valid.
     *
     * @param token internal token header value
     * @return {@code true} when the configured internal token matches
     */
    public boolean validateInternal(String token) {
        return constantTimeEquals(properties.getInternalToken(), token);
    }

    private static boolean constantTimeEquals(String expected, String actual) {
        if (expected == null
                || expected.isBlank()
                || actual == null
                || actual.isBlank()) {
            return false;
        }
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                actual.getBytes(StandardCharsets.UTF_8));
    }
}
