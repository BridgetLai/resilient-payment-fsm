package com.resilientpay.payment.redis;

import static org.assertj.core.api.Assertions.assertThat;

import com.resilientpay.payment.AbstractIntegrationTest;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * Exercises the lock-free pre-filters and the owner-token distributed lock against real Redis.
 *
 * <p>Every test uses the documented key formats and removes its keys afterwards because the Redis
 * Testcontainer is shared by all integration tests in the JVM.
 */
class RedisDefenceTest extends AbstractIntegrationTest {

    private static final String ORDER_LOCK_KEY = RedisKeys.orderLock(1);
    private static final String IDEMPOTENCY_KEY = RedisKeys.idempotency("order-1");
    private static final String COOLDOWN_KEY = RedisKeys.refundCooldown(1, 2, 1);

    @Autowired
    private DistributedLock lock;

    @Autowired
    private IdempotencyFilter idempotency;

    @Autowired
    private RefundCooldownFilter cooldown;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @AfterEach
    void cleanUp() {
        redisTemplate.delete(List.of(ORDER_LOCK_KEY, IDEMPOTENCY_KEY, COOLDOWN_KEY));
    }

    @Test
    void keysUseDocumentedFormats() {
        assertThat(RedisKeys.orderLock(7)).isEqualTo("lock:order:7");
        assertThat(RedisKeys.itemLock(8)).isEqualTo("lock:order_item:8");
        assertThat(RedisKeys.idempotency("abc")).isEqualTo("idempotency:abc");
        assertThat(RedisKeys.refundCooldown(1, 2, 3)).isEqualTo("cooldown:refund:1:2:3");
    }

    @Test
    void lockCannotBeReleasedByAnotherOwner() {
        var a = lock.tryLock(ORDER_LOCK_KEY, Duration.ofSeconds(5)).orElseThrow();
        var b = lock.tryLock(ORDER_LOCK_KEY, Duration.ofSeconds(5));
        assertThat(b).isEmpty();
        a.release();
        assertThat(lock.tryLock(ORDER_LOCK_KEY, Duration.ofSeconds(5))).isPresent();
    }

    @Test
    void releaseNeverDeletesAnotherOwnersLock() {
        var handle = lock.tryLock(ORDER_LOCK_KEY, Duration.ofSeconds(5)).orElseThrow();
        // Simulates the lock expiring and being re-acquired by a different owner.
        redisTemplate.opsForValue().set(ORDER_LOCK_KEY, "other-owner", Duration.ofSeconds(5));

        assertThat(handle.release()).isFalse();
        assertThat(redisTemplate.opsForValue().get(ORDER_LOCK_KEY)).isEqualTo("other-owner");
    }

    @Test
    void idempotencyKeyIsSingleUseUntilTtl() {
        assertThat(idempotency.tryAcquire("order-1", Duration.ofSeconds(5))).isTrue();
        assertThat(idempotency.tryAcquire("order-1", Duration.ofSeconds(5))).isFalse();
    }

    @Test
    void cooldownIsBypassableWithForce() {
        assertThat(cooldown.tryAcquire(1, 2, 1, false)).isTrue();
        assertThat(cooldown.tryAcquire(1, 2, 1, false)).isFalse();
        assertThat(cooldown.tryAcquire(1, 2, 1, true)).isTrue();
    }
}
