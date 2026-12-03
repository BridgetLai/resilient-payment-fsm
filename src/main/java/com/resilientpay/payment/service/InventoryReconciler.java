package com.resilientpay.payment.service;

import com.resilientpay.payment.domain.order.OrderState;
import com.resilientpay.payment.persistence.entity.InventoryReservationEntity;
import com.resilientpay.payment.persistence.entity.OrderEntity;
import com.resilientpay.payment.persistence.entity.StoreInventoryEntity;
import com.resilientpay.payment.persistence.repository.InventoryReservationRepository;
import com.resilientpay.payment.persistence.repository.StoreInventoryRepository;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Reconciles the local store pool with its open reservations and reports discrepancies.
 *
 * <p>This is the local half of the daily inventory reconciliation: it compares
 * {@code pos_hold_qty} with the sum of open reservation quantities per SKU, surfaces units taken
 * from the online allocation, and flags reservations still open on orders that should have
 * consumed or released them. Propagation of the findings to operations is the caller's
 * responsibility; re-sourcing online orders and refunding them remain outside this repository.
 */
@Service
public class InventoryReconciler {

    /**
     * Order states on which an open reservation can only be an orphan.
     *
     * <p>{@code AMOUNT_MISMATCH} is deliberately absent: inventory is frozen in that state until
     * {@code RESOLVE_MISMATCH}. {@code PAID} is present because a captured sale must have consumed
     * its reservation.
     */
    private static final Set<OrderState> ORPHAN_ORDER_STATES =
            EnumSet.of(
                    OrderState.PAID,
                    OrderState.PAY_FAILED,
                    OrderState.CLOSED,
                    OrderState.EXPIRED,
                    OrderState.FORCE_CLOSED,
                    OrderState.ABNORMAL_REFUNDING,
                    OrderState.REFUNDING,
                    OrderState.PARTIAL_REFUNDED,
                    OrderState.FULL_REFUNDED);

    /** Reason code for a pool hold that does not match the sum of open reservations. */
    public static final String REASON_POS_HOLD_MISMATCH = "POS_HOLD_MISMATCH";

    /** Reason code for units promised to online orders that an in-store sale took. */
    public static final String REASON_ONLINE_ALLOCATION_SHORTFALL = "ONLINE_ALLOCATION_SHORTFALL";

    /** Reason code for a reservation still open on an order that should have closed it. */
    public static final String REASON_ORPHAN_RESERVATION = "ORPHAN_RESERVATION";

    private final StoreInventoryRepository storeInventory;
    private final InventoryReservationRepository reservations;

    public InventoryReconciler(
            StoreInventoryRepository storeInventory,
            InventoryReservationRepository reservations) {
        this.storeInventory = storeInventory;
        this.reservations = reservations;
    }

    /**
     * Reconciliation finding for one SKU or reservation.
     *
     * @param orderId order identifier, or {@code 0} for a pool-level mismatch
     * @param orderNo business order number, or {@code null} for a pool-level mismatch
     * @param storeId store identifier
     * @param sku stock keeping unit
     * @param qty disputed quantity
     * @param reason reason code
     */
    public record Shortfall(
            long orderId, String orderNo, String storeId, String sku, int qty, String reason) {}

    /**
     * Compares the local pool for a store with its open reservations.
     *
     * @param storeId store to reconcile
     * @return findings, ordered by pool mismatches first and then by reservation
     */
    @Transactional(readOnly = true)
    public List<Shortfall> reconcileStore(String storeId) {
        List<InventoryReservationEntity> open =
                reservations.findByOrderStoreIdAndStatus(storeId, InventoryService.STATUS_RESERVED);

        Map<String, Integer> reservedBySku = new HashMap<>();
        for (InventoryReservationEntity reservation : open) {
            reservedBySku.merge(reservation.getSku(), reservation.getQuantity(), Integer::sum);
        }

        List<Shortfall> findings = new ArrayList<>();
        for (StoreInventoryEntity pool : storeInventory.findByStoreId(storeId)) {
            int reservedQty = reservedBySku.getOrDefault(pool.getSku(), 0);
            if (reservedQty != pool.getPosHoldQty()) {
                findings.add(
                        new Shortfall(
                                0L,
                                null,
                                storeId,
                                pool.getSku(),
                                Math.abs(pool.getPosHoldQty() - reservedQty),
                                REASON_POS_HOLD_MISMATCH));
            }
        }

        for (InventoryReservationEntity reservation : open) {
            OrderEntity order = reservation.getOrder();
            if (reservation.getShortfallQty() > 0) {
                findings.add(
                        new Shortfall(
                                order.getId(),
                                order.getOrderNo(),
                                storeId,
                                reservation.getSku(),
                                reservation.getShortfallQty(),
                                REASON_ONLINE_ALLOCATION_SHORTFALL));
            }
            if (ORPHAN_ORDER_STATES.contains(order.getStatus())) {
                findings.add(
                        new Shortfall(
                                order.getId(),
                                order.getOrderNo(),
                                storeId,
                                reservation.getSku(),
                                reservation.getQuantity(),
                                REASON_ORPHAN_RESERVATION));
            }
        }
        return List.copyOf(findings);
    }
}
