package com.resilientpay.payment.inventory;

/**
 * Port for the external inventory system.
 *
 * <p>Every method must be idempotent on {@link InventoryRequest#idempotencyKey()}. Implementations
 * must not be called while an order lock is held; the outbox relay owns delivery.
 */
public interface InventoryClient {

    /**
     * Reserves stock for an order item.
     *
     * @param request command details
     * @return normalized acknowledgement
     */
    InventoryResult reserve(InventoryRequest request);

    /**
     * Consumes previously reserved stock.
     *
     * @param request command details
     * @return normalized acknowledgement
     */
    InventoryResult consume(InventoryRequest request);

    /**
     * Releases previously reserved stock.
     *
     * @param request command details
     * @return normalized acknowledgement
     */
    InventoryResult release(InventoryRequest request);
}
