package com.resilientpay.payment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.resilientpay.payment.AbstractIntegrationTest;
import com.resilientpay.payment.domain.order.OrderEvent;
import com.resilientpay.payment.domain.order.OrderState;
import com.resilientpay.payment.gateway.FakePaymentGateway;
import com.resilientpay.payment.gateway.GatewayScenario;
import com.resilientpay.payment.persistence.entity.StoreInventoryEntity;
import com.resilientpay.payment.persistence.repository.StoreInventoryRepository;
import com.resilientpay.payment.web.AuthPrincipal;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Exercises order creation, the active-basket guard, and order-number idempotency.
 *
 * <p>The tests are not transactional: creation commits its own local transaction and then calls
 * the gateway outside it, so committed state is part of the behaviour under test. Every test uses
 * a unique store, basket, and order number to stay independent of the shared containers.
 */
class OrderServiceTest extends AbstractIntegrationTest {

    @Autowired OrderService orders;

    @Autowired OrderQueryService queries;

    @Autowired InventoryService inventory;

    @Autowired FakePaymentGateway gateway;

    @Autowired PaymentPipeline pipeline;

    @Autowired StoreInventoryRepository storeInventory;

    private String store;
    private String basket;
    private String orderNo;

    @BeforeEach
    void setUp() {
        String suffix = UUID.randomUUID().toString();
        store = "S-" + suffix;
        basket = "basket-" + suffix;
        orderNo = "A1-" + suffix;
        gateway.reset();
        seedPool("SKU-1", 10);
    }

    @Test
    void createReservesInventoryAndReturnsPaymentCode() {
        var order = orders.create(command(orderNo));

        assertThat(order.status()).isEqualTo(OrderState.PAYING);
        assertThat(order.channelTxId()).isEqualTo("fake-tx-" + orderNo);
        assertThat(inventory.hasOpenReservations(order.id())).isTrue();
    }

    @Test
    void duplicateOrderNoReturnsExistingOrder() {
        var first = orders.create(command(orderNo));
        var second = orders.create(command(orderNo));

        assertThat(second.id()).isEqualTo(first.id());
        assertThat(second.channelTxId()).isEqualTo(first.channelTxId());
    }

    @Test
    void secondActiveOrderForBasketIsRejected() {
        orders.create(command(orderNo));

        assertThatThrownBy(() -> orders.create(command(orderNo + "-2")))
                .isInstanceOf(ActivePaymentExistsException.class);
    }

    @Test
    void payFailedOrderDoesNotBlockTheBasket() {
        orders.create(command(orderNo));
        gateway.script(GatewayScenario.PAY_FAILED, orderNo);
        pipeline.handle(
                new TriggerCommand(
                        OrderEvent.PAY_FAILED,
                        orderNo,
                        null,
                        null,
                        false,
                        false,
                        "GATEWAY_WEBHOOK"));

        var second = orders.create(command(orderNo + "-2"));

        assertThat(second.status()).isEqualTo(OrderState.PAYING);
    }

    @Test
    void readIsBoundToTheTokenStore() {
        var created = orders.create(command(orderNo));

        var otherStore =
                new AuthPrincipal(
                        "M001", "S-OTHER-" + UUID.randomUUID(), "T01", Set.of("order:read"), false);
        assertThatThrownBy(() -> queries.get(orderNo, otherStore))
                .isInstanceOf(OrderNotFoundException.class);

        var visible =
                queries.get(
                        orderNo,
                        new AuthPrincipal("M001", store, "T01", Set.of("order:read"), false));
        assertThat(visible.id()).isEqualTo(created.id());
    }

    private OrderCommand command(String merchantOrderNo) {
        return new OrderCommand(
                merchantOrderNo,
                store,
                "T01",
                basket,
                "CNY",
                List.of(new ItemCommand("SKU-1", 1)),
                "cashier-1");
    }

    private void seedPool(String sku, int allocatedQty) {
        StoreInventoryEntity pool = new StoreInventoryEntity();
        pool.setStoreId(store);
        pool.setSku(sku);
        pool.setAllocatedQty(allocatedQty);
        pool.setOnlineHoldQty(0);
        pool.setPosHoldQty(0);
        pool.setSafetyStock(0);
        storeInventory.saveAndFlush(pool);
    }
}
