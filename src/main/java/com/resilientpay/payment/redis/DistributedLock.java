package com.resilientpay.payment.redis;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * Owner-token distributed lock built directly on Redis primitives.
 *
 * <p>Acquisition uses {@code SET key owner NX PX ttl}; a caller that cannot acquire the lock
 * retries with a bounded spin and gives up after roughly 200 ms instead of waiting indefinitely.
 * Release runs the owner-checked Lua script, so a caller can never delete a lock that has expired
 * and been re-acquired by somebody else.
 *
 * <p>Locks are short-lived by design: they only cover the short local transaction, never a remote
 * gateway call.
 */
@Component
public class DistributedLock {

    /** Maximum total time spent spinning for a contended lock. */
    private static final Duration MAX_WAIT = Duration.ofMillis(200);

    /** Delay between acquisition attempts while spinning. */
    private static final Duration RETRY_INTERVAL = Duration.ofMillis(10);

    private final StringRedisTemplate redisTemplate;

    public DistributedLock(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    /**
     * Tries to acquire the lock on {@code key} within the bounded wait.
     *
     * @param key lock key, usually built with {@link RedisKeys}
     * @param ttl lock lease time; must be positive
     * @return a handle when the lock was acquired, otherwise {@link Optional#empty()}
     */
    public Optional<LockHandle> tryLock(String key, Duration ttl) {
        Objects.requireNonNull(key, "key must not be null");
        Objects.requireNonNull(ttl, "ttl must not be null");
        if (ttl.isZero() || ttl.isNegative()) {
            throw new IllegalArgumentException("ttl must be positive");
        }

        long deadline = System.nanoTime() + MAX_WAIT.toNanos();
        while (true) {
            String owner = UUID.randomUUID().toString();
            Boolean acquired = redisTemplate.opsForValue().setIfAbsent(key, owner, ttl);
            if (Boolean.TRUE.equals(acquired)) {
                return Optional.of(new LockHandle(redisTemplate, key, owner));
            }
            if (System.nanoTime() >= deadline) {
                return Optional.empty();
            }
            try {
                Thread.sleep(RETRY_INTERVAL.toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return Optional.empty();
            }
        }
    }

    /**
     * Handle for a lock owned by this caller.
     *
     * <p>{@link #release()} is safe to call more than once: the Lua script only deletes the key
     * while the stored owner token still matches this handle.
     */
    public static final class LockHandle {

        private final StringRedisTemplate redisTemplate;
        private final String key;
        private final String owner;

        private LockHandle(StringRedisTemplate redisTemplate, String key, String owner) {
            this.redisTemplate = redisTemplate;
            this.key = key;
            this.owner = owner;
        }

        /**
         * Releases the lock if it is still owned by this handle.
         *
         * @return {@code true} when the lock was deleted, {@code false} when it had already
         *     expired and possibly been acquired by another owner
         */
        public boolean release() {
            Long deleted =
                    redisTemplate.execute(LuaScripts.RELEASE_IF_OWNER, List.of(key), owner);
            return deleted != null && deleted == 1L;
        }

        /** @return the lock key held by this handle */
        public String key() {
            return key;
        }
    }
}
