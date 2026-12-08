package com.resilientpay.payment.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.resilientpay.payment.config.SecurityProperties;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Clock;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Applies a fixed-window request budget per credential.
 *
 * <p>The credential is the bearer token, then the internal token, then the remote address. A
 * rejected request receives the standard error envelope and a {@code Retry-After} header.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class RateLimitFilter extends OncePerRequestFilter {

    private static final String BEARER_PREFIX = "Bearer ";
    private static final String INTERNAL_TOKEN_HEADER = "X-Internal-Token";
    private static final String API_PREFIX = "/api/";
    private static final String WEBHOOK_PREFIX = "/api/v1/webhooks/";
    private static final String RATE_LIMITED = "RATE_LIMITED";
    private static final int MAX_TRACKED_KEYS = 10_000;

    private final SecurityProperties properties;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final ConcurrentMap<String, Window> windows = new ConcurrentHashMap<>();

    public RateLimitFilter(
            SecurityProperties properties, ObjectMapper objectMapper, Clock clock) {
        this.properties = Objects.requireNonNull(properties, "properties");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain)
            throws ServletException, IOException {
        String path = request.getRequestURI();
        // Reads are not metered, and webhook delivery is authenticated by signature and must not
        // be rejected with a status the gateway contract does not define.
        if (!path.startsWith(API_PREFIX)
                || path.startsWith(WEBHOOK_PREFIX)
                || !"POST".equalsIgnoreCase(request.getMethod())) {
            filterChain.doFilter(request, response);
            return;
        }

        String key = credentialKey(request);
        long now = clock.instant().getEpochSecond();
        long windowSeconds = Math.max(1, properties.getRateLimitWindow().toSeconds());
        Window window =
                windows.compute(
                        key,
                        (ignored, existing) -> {
                            if (existing == null
                                    || now - existing.windowStartEpochSecond() >= windowSeconds) {
                                return new Window(now, 1);
                            }
                            return new Window(
                                    existing.windowStartEpochSecond(), existing.count() + 1);
                        });

        if (windows.size() > MAX_TRACKED_KEYS) {
            windows.entrySet().removeIf(entry -> now - entry.getValue().windowStartEpochSecond()
                    >= windowSeconds);
        }

        if (window.count() > properties.getRateLimitRequests()) {
            long retryAfter = Math.max(1, windowSeconds - (now - window.windowStartEpochSecond()));
            response.setStatus(429);
            response.setHeader("Retry-After", Long.toString(retryAfter));
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.setCharacterEncoding("UTF-8");
            String requestId = (String) request.getAttribute(RequestIdFilter.REQUEST_ID_ATTRIBUTE);
            ApiError error =
                    new ApiError(
                            RATE_LIMITED,
                            "Rate limit exceeded",
                            requestId,
                            Map.of("retryAfterSeconds", retryAfter));
            objectMapper.writeValue(response.getWriter(), error);
            return;
        }

        filterChain.doFilter(request, response);
    }

    private static String credentialKey(HttpServletRequest request) {
        String authorization = request.getHeader("Authorization");
        if (authorization != null && authorization.startsWith(BEARER_PREFIX)) {
            return "bearer:" + authorization.substring(BEARER_PREFIX.length()).trim();
        }
        String internal = request.getHeader(INTERNAL_TOKEN_HEADER);
        if (internal != null && !internal.isBlank()) {
            return "internal:" + internal;
        }
        return "ip:" + request.getRemoteAddr();
    }

    private record Window(long windowStartEpochSecond, int count) {}
}
