package com.resilientpay.payment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.resilientpay.payment.AbstractIntegrationTest;
import com.resilientpay.payment.domain.context.PaymentEventPayload;
import com.resilientpay.payment.domain.money.Money;
import com.resilientpay.payment.domain.order.OrderEvent;
import com.resilientpay.payment.domain.order.OrderLineMode;
import com.resilientpay.payment.domain.order.TerminalType;
import com.resilientpay.payment.domain.order.OrderState;
import com.resilientpay.payment.gateway.FakePaymentGateway;
import com.resilientpay.payment.gateway.GatewayMode;
import com.resilientpay.payment.gateway.GatewayScenario;
import com.resilientpay.payment.persistence.entity.StoreInventoryEntity;
import com.resilientpay.payment.persistence.repository.StoreInventoryRepository;
import com.resilientpay.payment.web.AuthPrincipal;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Exercises order creation, the active-basket guard, and order-number idempotency.
 *
 * <p>The tests are not transactional: creation commits its own local transaction and then calls
 * the gateway outside it, so committed state is part of the behaviour under test. Every test uses
 * a unique store, basket, and order number to stay independent of the shared containers. Test
 * names carry the invariant id required by {@code docs/invariants.md}.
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
    void inv2_createReservesInventoryAndReturnsPaymentCode() {
        var order = orders.create(command(orderNo));

        assertThat(order.status()).isEqualTo(OrderState.PAYING);
        assertThat(order.channelTxId()).isEqualTo("fake-tx-" + orderNo);
        assertThat(inventory.hasOpenReservations(order.id())).isTrue();
    }

    @Test
    void inv2_duplicateOrderNoReturnsExistingOrder() {
        var first = orders.create(command(orderNo));
        var second = orders.create(command(orderNo));

        assertThat(second.id()).isEqualTo(first.id());
        assertThat(second.channelTxId()).isEqualTo(first.channelTxId());
    }

    @Test
    void inv2_duplicateCreateReturnsTheSamePaymentCodeWithoutANewTransaction() {
        var first = orders.createWithDetails(command(orderNo));
        var second = orders.createWithDetails(command(orderNo));

        assertThat(first.duplicate()).isFalse();
        assertThat(first.qrCode()).isNotBlank();
        assertThat(first.paymentExpiresAt()).isNotNull();
        assertThat(second.duplicate()).isTrue();
        assertThat(second.order().id()).isEqualTo(first.order().id());
        assertThat(second.qrCode()).isEqualTo(first.qrCode());
        assertThat(second.paymentExpiresAt()).isEqualTo(first.paymentExpiresAt());
    }

    @Test
    void inv2_duplicateOrderNoWithDifferentContentIsRejected() {
        orders.create(command(orderNo));
        var changed =
                new OrderCommand(
                        orderNo,
                        store,
                        "T01",
                        basket,
                        "CNY",
                        List.of(new ItemCommand("SKU-1", 2)),
                        "cashier-1");

        assertThatThrownBy(() -> orders.create(changed))
                .isInstanceOf(DuplicateOrderException.class);
    }

    @Test
    void inv2_gatewayOutageKeepsTheOrderPayingAndRetrySucceeds() {
        gateway.setMode(GatewayMode.DOWN);

        assertThatThrownBy(() -> orders.create(command(orderNo)))
                .isInstanceOf(GatewayUnavailableException.class);

        var pending = queries.get(orderNo, null);
        assertThat(pending.status()).isEqualTo(OrderState.PAYING);
        assertThat(pending.channelTxId()).isNull();
        assertThat(inventory.hasOpenReservations(pending.id())).isTrue();

        gateway.setMode(GatewayMode.UP);
        var retried = orders.create(command(orderNo));
        assertThat(retried.status()).isEqualTo(OrderState.PAYING);
        assertThat(retried.channelTxId()).isEqualTo("fake-tx-" + orderNo);
    }

    @Test
    void inv5_retryAfterFailureDoesNotAttachAPaymentToTheTerminalOrder() {
        gateway.setMode(GatewayMode.DOWN);
        assertThatThrownBy(() -> orders.create(command(orderNo)))
                .isInstanceOf(GatewayUnavailableException.class);
        pipeline.handle(
                new TriggerCommand(
                        OrderEvent.PAY_FAILED,
                        orderNo,
                        null,
                        null,
                        false,
                        false,
                        "GATEWAY_WEBHOOK"));
        gateway.setMode(GatewayMode.UP);
        int callsBefore = gateway.initiateCalls();

        var snapshot = orders.create(command(orderNo));

        assertThat(snapshot.status()).isEqualTo(OrderState.PAY_FAILED);
        assertThat(snapshot.channelTxId()).isNull();
        assertThat(gateway.initiateCalls()).isEqualTo(callsBefore);
    }

    @Test
    void inv2_concurrentRetriesAfterAGatewayOutageReturnTheSamePaymentCode() throws Exception {
        gateway.setMode(GatewayMode.DOWN);
        assertThatThrownBy(() -> orders.create(command(orderNo)))
                .isInstanceOf(GatewayUnavailableException.class);
        gateway.setMode(GatewayMode.UP);

        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first =
                    pool.submit(
                            () -> {
                                start.await();
                                return orders.create(command(orderNo));
                            });
            var second =
                    pool.submit(
                            () -> {
                                start.await();
                                return orders.create(command(orderNo));
                            });
            start.countDown();
            var one = first.get(15, TimeUnit.SECONDS);
            var two = second.get(15, TimeUnit.SECONDS);

            assertThat(one.channelTxId()).isEqualTo("fake-tx-" + orderNo);
            assertThat(two.channelTxId()).isEqualTo(one.channelTxId());
        }
    }

    @Test
    void channelIsPersistedAndMustMatchOnDuplicateOrderNo() {
        var jdpay =
                new OrderCommand(
                        orderNo,
                        store,
                        "T01",
                        basket,
                        "CNY",
                        List.of(new ItemCommand("SKU-1", 1)),
                        "cashier-1",
                        "jdpay");

        var created = orders.create(jdpay);

        assertThat(created.channel()).isEqualTo("jdpay");

        var changed =
                new OrderCommand(
                        orderNo,
                        store,
                        "T01",
                        basket,
                        "CNY",
                        List.of(new ItemCommand("SKU-1", 1)),
                        "cashier-1",
                        "wechat");
        assertThatThrownBy(() -> orders.create(changed))
                .isInstanceOf(DuplicateOrderException.class);
    }

    @Test
    void inv2_oversizedSkuIsRejectedBeforeTheDatabase() {
        var oversized =
                new OrderCommand(
                        orderNo,
                        store,
                        "T01",
                        basket,
                        "CNY",
                        List.of(new ItemCommand("X".repeat(65), 1)),
                        "cashier-1");

        assertThatThrownBy(() -> orders.create(oversized))
                .isInstanceOf(InvalidOrderException.class);
    }

    @Test
    void inv7_secondActiveOrderForBasketIsRejected() {
        orders.create(command(orderNo));

        assertThatThrownBy(() -> orders.create(command(orderNo + "-2")))
                .isInstanceOf(ActivePaymentExistsException.class);
    }

    @Test
    void inv7_amountMismatchAlsoBlocksTheBasket() {
        orders.create(command(orderNo));
        var mismatch =
                new PaymentEventPayload(
                        "event-1",
                        OrderEvent.PAY_SUCCESS,
                        "M001",
                        orderNo,
                        "fake-tx-" + orderNo,
                        new Money("CNY", 1L),
                        Instant.now(),
                        null);
        pipeline.handle(
                new TriggerCommand(
                        OrderEvent.PAY_SUCCESS,
                        orderNo,
                        null,
                        mismatch,
                        false,
                        false,
                        "GATEWAY_WEBHOOK"));
        assertThat(queries.get(orderNo, null).status()).isEqualTo(OrderState.AMOUNT_MISMATCH);

        assertThatThrownBy(() -> orders.create(command(orderNo + "-2")))
                .isInstanceOf(ActivePaymentExistsException.class);
    }

    @Test
    void inv5_payFailedOrderDoesNotBlockTheBasket() {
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

    @Test
    void p0_1_skuOrderSendsLineItemsToGateway() {
        // Given / When
        orders.create(command(orderNo));

        // Then
        var command = gateway.lastInitiationCommand();
        assertThat(command.lineItems()).hasSize(1);
        assertThat(command.lineItems().get(0).sku()).isEqualTo("SKU-1");
        assertThat(command.lineItems().get(0).qty()).isEqualTo(1);
    }

    @Test
    void p0_1_amountOnlyOrderSendsNoLineItemsToGateway() {
        // Given
        OrderCommand command =
                new OrderCommand(
                        orderNo,
                        "MERCHANT-H",
                        null,
                        null,
                        null,
                        "CNY",
                        TerminalType.H5,
                        OrderLineMode.AMOUNT_ONLY,
                        500L,
                        null,
                        List.of(),
                        "cashier-1",
                        "default");

        // When
        var order = orders.create(command);

        // Then
        assertThat(order.orderLineMode()).isEqualTo(OrderLineMode.AMOUNT_ONLY);
        assertThat(gateway.lastInitiationCommand().lineItems()).isEmpty();
    }
}
