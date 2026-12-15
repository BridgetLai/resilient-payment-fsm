package com.resilientpay.payment.service;

import java.util.List;

/**
 * Result of a reservation attempt.
 *
 * @param reserved whether the whole order was held
 * @param shortfallQty total units taken from online-held stock
 * @param reservationIds persisted reservation identifiers in item order
 */
public record InventoryReservationResult(
        boolean reserved, int shortfallQty, List<Long> reservationIds) {

    public InventoryReservationResult {
        reservationIds = reservationIds == null ? List.of() : List.copyOf(reservationIds);
    }

    /** Result used when inventory is disabled. */
    public static InventoryReservationResult noopReserved() {
        return new InventoryReservationResult(true, 0, List.of());
    }
}
