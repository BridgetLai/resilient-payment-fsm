package com.resilientpay.payment.service;

import com.resilientpay.payment.domain.order.OrderItemSnapshot;
import com.resilientpay.payment.domain.order.OrderSnapshot;
import java.util.List;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

/** No-op inventory implementation used by deployments without local store stock. */
@Service
@ConditionalOnProperty(prefix = "inventory", name = "mode", havingValue = "none")
public class NoopInventoryService implements InventoryPort {

    @Override
    public boolean enabled() {
        return false;
    }

    @Override
    public InventoryReservationResult reserve(
            OrderSnapshot order, List<OrderItemSnapshot> items) {
        return InventoryReservationResult.noopReserved();
    }

    @Override
    public void consume(long orderId) {
        // No local reservations exist in this mode.
    }

    @Override
    public void release(long orderId) {
        // No local reservations exist in this mode.
    }

    @Override
    public boolean hasOpenReservations(long orderId) {
        return false;
    }
}
