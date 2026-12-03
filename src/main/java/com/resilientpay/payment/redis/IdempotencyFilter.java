package com.resilientpay.payment.redis;

import java.time.Duration;
import java.util.Objects;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * Lock-free request idempotency pre-filter.
 *
 * <p>Uses the atomic {@code SET idempotency:{key} 1 NX EX ttl} primitive: the first caller wins
 * and every duplicate within the TTL is rejected before any database or gateway work starts. The
 * marker is a hint, not the source of truth; the database uniqueness constraints remain the final
 * guard.
 */
@Component
public class IdempotencyFilter {

    private static final String MARKER = "1";

    private final StringRedisTemplate redisTemplate;

    public IdempotencyFilter(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    /**
     * Claims the idempotency key for this request.
     *
     * @param key client-supplied request identifier
     * @param ttl how long the claim lasts; must be positive
     * @return {@code true} when this caller claimed the key, {@code false} on a duplicate
     */
    public boolean tryAcquire(String key, Duration ttl) {
        Objects.requireNonNull(key, "key must not be null");
        Objects.requireNonNull(ttl, "ttl must not be null");
        if (ttl.isZero() || ttl.isNegative()) {
            throw new IllegalArgumentException("ttl must be positive");
        }
        Boolean acquired =
                redisTemplate
                        .opsForValue()
                        .setIfAbsent(RedisKeys.idempotency(key), MARKER, ttl);
        return Boolean.TRUE.equals(acquired);
    }

    /**
     * Releases a previously claimed key so a failed request can be retried immediately.
     *
     * <p>The database unique constraints remain the source of truth; releasing the hint never
     * risks a duplicate order.
     *
     * @param key client-supplied request identifier
     */
    public void release(String key) {
        Objects.requireNonNull(key, "key must not be null");
        redisTemplate.delete(RedisKeys.idempotency(key));
    }
}
