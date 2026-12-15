package com.resilientpay.payment.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.resilientpay.payment.AbstractIntegrationTest;
import com.resilientpay.payment.persistence.entity.StoreInventoryEntity;
import com.resilientpay.payment.persistence.repository.InventoryReservationRepository;
import com.resilientpay.payment.persistence.repository.StoreInventoryRepository;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;

/** Verifies that a platform deployment can disable local store inventory. */
@TestPropertySource(properties = "inventory.mode=none")
class InventoryModeNoneTest extends AbstractIntegrationTest {

    @Autowired OrderService orders;

    @Autowired StoreInventoryRepository storeInventory;

    @Autowired InventoryReservationRepository reservations;

    private String store;
    private String sku;

    @BeforeEach
    void setUp() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        store = "S-" + suffix;
        sku = "SKU-" + suffix;
        StoreInventoryEntity pool = new StoreInventoryEntity();
        pool.setStoreId(store);
        pool.setSku(sku);
        pool.setAllocatedQty(10);
        pool.setOnlineHoldQty(0);
        pool.setPosHoldQty(0);
        pool.setSafetyStock(0);
        storeInventory.saveAndFlush(pool);
    }

    @Test
    void p0_1_noopInventoryModeCreatesOrderWithoutReservation() {
        // Given
        String orderNo = "A1-" + UUID.randomUUID().toString().substring(0, 8);
        OrderCommand command =
                new OrderCommand(
                        orderNo,
                        store,
                        "T01",
                        "basket-" + orderNo,
                        "CNY",
                        List.of(new ItemCommand(sku, 1)),
                        "cashier-1");

        // When
        var order = orders.create(command);

        // Then
        assertThat(
                        reservations.findByOrderIdAndStatus(
                                order.id(), InventoryService.STATUS_RESERVED))
                .isEmpty();
    }
}
