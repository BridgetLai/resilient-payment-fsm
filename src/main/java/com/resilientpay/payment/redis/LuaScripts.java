package com.resilientpay.payment.redis;

import org.springframework.data.redis.core.script.DefaultRedisScript;

/**
 * Lua scripts executed atomically by Redis.
 *
 * <p>No Redisson or other lock library is used. The only script needed for coordination is the
 * owner-checked release: compare the stored owner token and delete the key only when it still
 * belongs to the caller, so an expired lock that was re-acquired by another owner is never
 * deleted by the previous owner.
 */
public final class LuaScripts {

    /**
     * Deletes {@code KEYS[1]} only when its value equals {@code ARGV[1]}.
     *
     * <p>Returns {@code 1} when the key was deleted and {@code 0} otherwise.
     */
    public static final DefaultRedisScript<Long> RELEASE_IF_OWNER =
            new DefaultRedisScript<>(
                    "if redis.call('get', KEYS[1]) == ARGV[1] then "
                            + "return redis.call('del', KEYS[1]) else return 0 end",
                    Long.class);

    private LuaScripts() {}
}
