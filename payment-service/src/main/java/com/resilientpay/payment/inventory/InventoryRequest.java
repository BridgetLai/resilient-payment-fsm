package com.resilientpay.payment.inventory;

/**
 * One inventory command sent to the external inventory system.
 *
 * @param idempotencyKey stable key, {@code action:orderId:itemId}
 * @param orderNo merchant order number
 * @param storeId store whose inventory is affected
 * @param itemId order item identifier
 * @param sku stock keeping unit
 * @param quantity units to reserve, consume, or release
 */
public record InventoryRequest(
        String idempotencyKey,
        String orderNo,
        String storeId,
        long itemId,
        String sku,
        int quantity) {}
