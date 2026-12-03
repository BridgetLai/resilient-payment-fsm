package com.resilientpay.payment.redis;

import java.time.Duration;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * Reverse-flow cooldown for refund requests only.
 *
 * <p>Accidental duplicate refunds after a modal re-opens are rejected for ten seconds per
 * order/item/quantity tuple using {@code SET cooldown:refund:{orderId}:{itemId}:{qty} 1 NX EX 10}.
 * Forward order creation and payment attempts are never throttled by this filter.
 *
 * <p>A manager-initiated {@code force} request bypasses the cooldown entirely; authorisation for
 * that path is enforced by the web layer, not here.
 */
@Component
public class RefundCooldownFilter {

    /** Fixed sliding window from the specification. */
    private static final Duration COOLDOWN = Duration.ofSeconds(10);

    private static final String MARKER = "1";

    private final StringRedisTemplate redisTemplate;

    public RefundCooldownFilter(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    /**
     * Checks and claims the refund cooldown window.
     *
     * @param orderId local order id
     * @param itemId order item id
     * @param qty refund quantity
     * @param force when {@code true} the cooldown is bypassed
     * @return {@code true} when the request may proceed, {@code false} during an active cooldown
     */
    public boolean tryAcquire(long orderId, long itemId, int qty, boolean force) {
        if (force) {
            return true;
        }
        Boolean acquired =
                redisTemplate
                        .opsForValue()
                        .setIfAbsent(
                                RedisKeys.refundCooldown(orderId, itemId, qty), MARKER, COOLDOWN);
        return Boolean.TRUE.equals(acquired);
    }
}
