package com.resilientpay.payment.redis;

import java.util.Objects;

/**
 * Canonical Redis key formats used by the distributed defences.
 *
 * <p>The formats are part of the operational contract: dashboards, alerting rules, and on-call
 * runbooks refer to these names, so they must not be changed casually.
 */
public final class RedisKeys {

    private RedisKeys() {}

    /**
     * Lock guarding a single order's state transitions.
     *
     * @param orderId local order id
     * @return {@code lock:order:{orderId}}
     */
    public static String orderLock(long orderId) {
        return "lock:order:" + orderId;
    }

    /**
     * Lock guarding a single order item, used for item-level refunds.
     *
     * @param itemId order item id
     * @return {@code lock:order_item:{itemId}}
     */
    public static String itemLock(long itemId) {
        return "lock:order_item:" + itemId;
    }

    /**
     * Request idempotency marker generated from the POS request id.
     *
     * @param key client-supplied request identifier
     * @return {@code idempotency:{key}}
     */
    public static String idempotency(String key) {
        Objects.requireNonNull(key, "key must not be null");
        return "idempotency:" + key;
    }

    /**
     * Reverse-flow cooldown marker for a refund attempt.
     *
     * @param orderId local order id
     * @param itemId order item id
     * @param qty refund quantity
     * @return {@code cooldown:refund:{orderId}:{itemId}:{qty}}
     */
    public static String refundCooldown(long orderId, long itemId, int qty) {
        return "cooldown:refund:" + orderId + ":" + itemId + ":" + qty;
    }

    /**
     * Replay-guard marker for a webhook nonce.
     *
     * @param nonce unique per webhook request
     * @return {@code replay:nonce:{nonce}}
     */
    public static String webhookNonce(String nonce) {
        Objects.requireNonNull(nonce, "nonce must not be null");
        return "replay:nonce:" + nonce;
    }
}
