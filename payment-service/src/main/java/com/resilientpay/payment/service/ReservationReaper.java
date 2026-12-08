package com.resilientpay.payment.service;

import com.resilientpay.payment.domain.order.OrderState;
import com.resilientpay.payment.persistence.entity.InventoryReservationEntity;
import com.resilientpay.payment.persistence.entity.OrderEntity;
import com.resilientpay.payment.persistence.repository.InventoryReservationRepository;
import com.resilientpay.payment.persistence.repository.OrderRepository;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Releases inventory reservations left open on orders that can no longer be paid.
 *
 * <p>Normal terminal transitions release their own reservations. This reaper is the backstop for a
 * crash between the order CAS and the inventory release: it touches only reservations whose order
 * is terminal and unpaid, and never an active {@code PAYING} order.
 */
@Service
public class ReservationReaper {

    private static final Logger log = LoggerFactory.getLogger(ReservationReaper.class);

    private static final Set<OrderState> TERMINAL_UNPAID =
            Set.of(
                    OrderState.PAY_FAILED,
                    OrderState.CLOSED,
                    OrderState.EXPIRED,
                    OrderState.FORCE_CLOSED);

    private final InventoryReservationRepository reservations;
    private final OrderRepository orders;
    private final InventoryService inventory;

    public ReservationReaper(
            InventoryReservationRepository reservations,
            OrderRepository orders,
            InventoryService inventory) {
        this.reservations = Objects.requireNonNull(reservations, "reservations");
        this.orders = Objects.requireNonNull(orders, "orders");
        this.inventory = Objects.requireNonNull(inventory, "inventory");
    }

    /** Releases every open reservation whose order is terminal and unpaid. */
    public void reap() {
        Set<Long> orderIds = new LinkedHashSet<>();
        for (InventoryReservationEntity reservation :
                reservations.findByStatus(InventoryService.STATUS_RESERVED)) {
            orderIds.add(reservation.getOrder().getId());
        }
        for (Long orderId : orderIds) {
            OrderEntity order = orders.findById(orderId).orElse(null);
            if (order == null || !TERMINAL_UNPAID.contains(order.getStatus())) {
                continue;
            }
            try {
                inventory.release(orderId);
            } catch (RuntimeException ex) {
                log.warn("Could not release orphan reservations for order {}", orderId, ex);
            }
        }
    }
}
