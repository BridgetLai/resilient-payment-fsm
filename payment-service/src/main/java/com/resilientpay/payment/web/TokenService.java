package com.resilientpay.payment.web;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.resilientpay.payment.config.SecurityProperties;
import com.resilientpay.payment.domain.order.TerminalType;
import com.resilientpay.payment.service.UnauthorizedException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Service;

/**
 * Issues and verifies compact HMAC-signed bearer tokens.
 *
 * <p>A token is {@code base64url(payloadJson) + "." + base64url(HMAC-SHA256(payloadJson))}. The
 * payload carries the credential type, tenant binding, scopes, and expiry. The signature and expiry
 * are both checked before any claim is trusted, so a caller cannot mint a token for another store
 * or terminal. Manager and internal service secrets remain separate constant-time comparisons.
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

    private static final String TYPE_POS = "pos";
    private static final String TYPE_OPS = "ops";
    private static final String ALGORITHM = "HmacSHA256";

    private final SecurityProperties properties;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final Base64.Encoder encoder = Base64.getUrlEncoder().withoutPadding();
    private final Base64.Decoder decoder = Base64.getUrlDecoder();

    public TokenService(
            SecurityProperties properties, ObjectMapper objectMapper, Clock clock) {
        this.properties = Objects.requireNonNull(properties, "properties");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * Issues a signed POS token.
     *
     * @param merchantId merchant the token belongs to, or {@code null}
     * @param storeId store the token is bound to
     * @param terminalId terminal the token is bound to
     * @param expiresAt absolute expiry
     * @return compact signed token
     */
    public String issuePos(
            String merchantId, String storeId, String terminalId, Instant expiresAt) {
        requireText(storeId, "storeId");
        requireText(terminalId, "terminalId");
        return issue(TYPE_POS, merchantId, storeId, terminalId, POS_SCOPES, expiresAt);
    }

    /**
     * Issues a signed operations token.
     *
     * @param merchantId merchant the token belongs to
     * @param expiresAt absolute expiry
     * @return compact signed token
     */
    public String issueOps(String merchantId, Instant expiresAt) {
        requireText(merchantId, "merchantId");
        return issue(TYPE_OPS, merchantId, null, null, OPS_SCOPES, expiresAt);
    }

    /**
     * Verifies a token and returns its principal, whatever its type.
     *
     * @param token compact signed token
     * @return authenticated principal
     * @throws UnauthorizedException when the signature, expiry, or claims are invalid
     */
    public AuthPrincipal parseBearer(String token) {
        return principal(verify(token));
    }

    /**
     * Verifies a token and requires the POS type.
     *
     * @param token compact signed token
     * @return POS principal
     * @throws UnauthorizedException when the token is not a valid POS token
     */
    public AuthPrincipal parsePos(String token) {
        Claims claims = verify(token);
        if (!TYPE_POS.equals(claims.type())) {
            throw new UnauthorizedException("A POS bearer token is required");
        }
        return principal(claims);
    }

    /**
     * Verifies a token and requires the operations type.
     *
     * @param token compact signed token
     * @return operations principal
     * @throws UnauthorizedException when the token is not a valid operations token
     */
    public AuthPrincipal parseOps(String token) {
        Claims claims = verify(token);
        if (!TYPE_OPS.equals(claims.type())) {
            throw new UnauthorizedException("An operations bearer token is required");
        }
        return principal(claims);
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

    private String issue(
            String type,
            String merchantId,
            String storeId,
            String terminalId,
            Set<String> scopes,
            Instant expiresAt) {
        Objects.requireNonNull(expiresAt, "expiresAt");
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("type", type);
        payload.put("merchantId", merchantId);
        payload.put("storeId", storeId);
        payload.put("terminalId", terminalId);
        payload.put("scopes", List.copyOf(scopes));
        payload.put("exp", expiresAt.getEpochSecond());
        try {
            String json = objectMapper.writeValueAsString(payload);
            String encodedPayload =
                    encoder.encodeToString(json.getBytes(StandardCharsets.UTF_8));
            byte[] signature = sign(encodedPayload.getBytes(StandardCharsets.UTF_8));
            return encodedPayload + "." + encoder.encodeToString(signature);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Token payload is not serializable", ex);
        }
    }

    private Claims verify(String token) {
        if (token == null || token.isBlank()) {
            throw new UnauthorizedException("A bearer token is required");
        }
        int separator = token.indexOf('.');
        if (separator <= 0 || separator == token.length() - 1) {
            throw new UnauthorizedException("Malformed bearer token");
        }
        String encodedPayload = token.substring(0, separator);
        String encodedSignature = token.substring(separator + 1);
        byte[] supplied;
        try {
            supplied = decoder.decode(encodedSignature);
        } catch (IllegalArgumentException ex) {
            throw new UnauthorizedException("Malformed bearer token");
        }
        byte[] expected = sign(encodedPayload.getBytes(StandardCharsets.UTF_8));
        if (!MessageDigest.isEqual(expected, supplied)) {
            throw new UnauthorizedException("Invalid bearer token signature");
        }

        TokenPayload payload;
        try {
            payload =
                    objectMapper.readValue(
                            decoder.decode(encodedPayload), TokenPayload.class);
        } catch (IllegalArgumentException | IOException ex) {
            throw new UnauthorizedException("Malformed bearer token payload");
        }
        Instant expiresAt = Instant.ofEpochSecond(payload.exp());
        if (!clock.instant().isBefore(expiresAt)) {
            throw new UnauthorizedException("Bearer token has expired");
        }
        if (payload.type() == null
                || (!TYPE_POS.equals(payload.type()) && !TYPE_OPS.equals(payload.type()))) {
            throw new UnauthorizedException("Unsupported bearer token type");
        }
        Set<String> scopes =
                payload.scopes() == null ? Set.of() : Set.copyOf(payload.scopes());
        return new Claims(
                payload.type(),
                payload.merchantId(),
                payload.storeId(),
                payload.terminalId(),
                payload.terminalType(),
                scopes,
                expiresAt);
    }

    private byte[] sign(byte[] payload) {
        String secret = properties.getTokenSecret();
        if (secret == null || secret.isBlank()) {
            throw new UnauthorizedException("Bearer token signing is not configured");
        }
        try {
            Mac mac = Mac.getInstance(ALGORITHM);
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), ALGORITHM));
            return mac.doFinal(payload);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HMAC-SHA256 is not available", ex);
        }
    }

    private static AuthPrincipal principal(Claims claims) {
        TerminalType terminalType =
                claims.terminalType() != null
                        ? claims.terminalType()
                        : (TYPE_POS.equals(claims.type()) ? TerminalType.POS : null);
        return new AuthPrincipal(
                claims.merchantId(),
                claims.storeId(),
                claims.terminalId(),
                claims.scopes(),
                false,
                terminalType);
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

    private static void requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " must not be blank");
        }
    }

    private record TokenPayload(
            String type,
            String merchantId,
            String storeId,
            String terminalId,
            TerminalType terminalType,
            List<String> scopes,
            long exp) {}

    private record Claims(
            String type,
            String merchantId,
            String storeId,
            String terminalId,
            TerminalType terminalType,
            Set<String> scopes,
            Instant expiresAt) {}
}
