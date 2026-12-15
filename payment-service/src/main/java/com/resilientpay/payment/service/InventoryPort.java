package com.resilientpay.payment.service;

import com.resilientpay.payment.domain.order.OrderItemSnapshot;
import com.resilientpay.payment.domain.order.OrderSnapshot;
import java.util.List;

/** Inventory reservation port; implementations may reserve locally or do nothing. */
public interface InventoryPort {

    /** Reports whether this port can reserve stock. */
    boolean enabled();

    /** Reserves every item for the order. */
    InventoryReservationResult reserve(OrderSnapshot order, List<OrderItemSnapshot> items);

    /** Consumes every open reservation of the order. */
    void consume(long orderId);

    /** Releases every open reservation of the order. */
    void release(long orderId);

    /** Reports whether the order still holds an open reservation. */
    boolean hasOpenReservations(long orderId);
}
