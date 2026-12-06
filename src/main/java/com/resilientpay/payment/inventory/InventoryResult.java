package com.resilientpay.payment.inventory;

import java.util.Objects;

/**
 * Result of one external inventory command.
 *
 * @param ack normalized acknowledgement
 * @param failureCode provider failure code, or {@code null} when accepted
 */
public record InventoryResult(InventoryAck ack, String failureCode) {

    public InventoryResult {
        Objects.requireNonNull(ack, "ack");
    }

    /** Normalized inventory acknowledgement. */
    public enum InventoryAck {
        /** The command was applied; the outbox row may be marked sent. */
        ACKED,
        /** A transient failure; retry with backoff. */
        RETRYABLE,
        /** A definitive rejection; dead-letter and alert. */
        REJECTED
    }

    /** Creates an accepted result. */
    public static InventoryResult accepted() {
        return new InventoryResult(InventoryAck.ACKED, null);
    }

    /** Creates a retryable failure. */
    public static InventoryResult retryable(String failureCode) {
        return new InventoryResult(InventoryAck.RETRYABLE, failureCode);
    }

    /** Creates a non-retryable rejection. */
    public static InventoryResult rejected(String failureCode) {
        return new InventoryResult(InventoryAck.REJECTED, failureCode);
    }
}
