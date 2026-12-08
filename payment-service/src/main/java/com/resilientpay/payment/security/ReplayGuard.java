package com.resilientpay.payment.security;

import com.resilientpay.payment.redis.RedisKeys;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * Anti-replay guard for signed webhooks.
 *
 * <p>Two checks protect the perimeter. First, the epoch-second timestamp must be within ±300
 * seconds of server UTC time, which bounds the usefulness of a captured request. Second, the nonce
 * is claimed with the atomic {@code SET replay:nonce:{nonce} 1 NX EX 600} primitive; the first
 * request wins and any replay inside the window is rejected. The nonce TTL is twice the allowed
 * clock skew: a request dated up to 300 seconds in the future remains timestamp-valid for up to
 * 600 seconds, so a shorter TTL would let it be replayed after its nonce had expired.
 */
@Component
public class ReplayGuard {

    /** Maximum allowed deviation from server time, in seconds. */
    static final long WINDOW_SECONDS = 300;

    /**
     * Nonce lifetime. Twice the window covers a future-dated timestamp for its full validity:
     * accepted at {@code now} with timestamp {@code now + 300}, it stays timestamp-valid until
     * {@code now + 600}, which is exactly when the nonce expires.
     */
    private static final Duration NONCE_TTL = Duration.ofSeconds(2 * WINDOW_SECONDS);
    private static final String MARKER = "1";

    private final StringRedisTemplate redisTemplate;
    private final Clock clock;

    public ReplayGuard(StringRedisTemplate redisTemplate, Clock clock) {
        this.redisTemplate = Objects.requireNonNull(redisTemplate, "redisTemplate must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    /**
     * Validates the timestamp and claims the nonce for the replay window.
     *
     * @param timestampEpochSeconds epoch-second timestamp from the webhook
     * @param nonce unique request nonce from the webhook
     * @throws ReplayRejectedException when the timestamp is outside ±300 seconds, the nonce is
     *     blank, or the nonce has already been used within the window
     */
    public void checkAndStore(long timestampEpochSeconds, String nonce) {
        if (nonce == null || nonce.isBlank()) {
            throw new ReplayRejectedException("Webhook nonce must not be blank");
        }
        long now = clock.instant().getEpochSecond();
        if (timestampEpochSeconds < now - WINDOW_SECONDS
                || timestampEpochSeconds > now + WINDOW_SECONDS) {
            throw new ReplayRejectedException("Webhook timestamp is outside the ±300 second window");
        }
        Boolean claimed =
                redisTemplate
                        .opsForValue()
                        .setIfAbsent(RedisKeys.webhookNonce(nonce), MARKER, NONCE_TTL);
        if (!Boolean.TRUE.equals(claimed)) {
            throw new ReplayRejectedException("Webhook nonce has already been used");
        }
    }
}
