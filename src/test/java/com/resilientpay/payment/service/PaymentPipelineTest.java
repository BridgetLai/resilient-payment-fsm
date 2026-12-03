package com.resilientpay.payment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

import com.resilientpay.payment.AbstractIntegrationTest;
import com.resilientpay.payment.domain.order.OrderEvent;
import com.resilientpay.payment.domain.order.OrderState;
import com.resilientpay.payment.gateway.GatewayPaymentObservation;
import com.resilientpay.payment.gateway.PaymentGatewayClient;
import com.resilientpay.payment.persistence.OrderFixtures;
import com.resilientpay.payment.persistence.entity.InventoryReservationEntity;
import com.resilientpay.payment.persistence.entity.OrderEntity;
import com.resilientpay.payment.persistence.repository.InventoryReservationRepository;
import com.resilientpay.payment.persistence.repository.OrderRepository;
import com.resilientpay.payment.redis.DistributedLock;
import com.resilientpay.payment.redis.RedisKeys;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * Verifies the pipeline's lock and gateway-I/O boundaries.
 *
 * <p>The gateway is replaced by a mock so the test can observe the Redis lock state at the exact
 * moment the guard observation is fetched. Orders are created directly through repositories so the
 * tests exercise the pipeline rather than order creation.
 */
class PaymentPipelineTest extends AbstractIntegrationTest {

    @Autowired PaymentPipeline pipeline;

    @Autowired OrderRepository orders;

    @Autowired InventoryReservationRepository reservations;

    @Autowired DistributedLock lock;

    @Autowired StringRedisTemplate redis;

    @MockBean PaymentGatewayClient gateway;

    @Test
    void gatewayObservationIsFetchedBeforeTheOrderLockIsTaken() {
        OrderEntity order = saveOrder(Instant.now().minusSeconds(60));
        AtomicReference<Boolean> lockHeldDuringCall = new AtomicReference<>();
        when(gateway.queryPayment(order.getOrderNo()))
                .thenAnswer(
                        invocation -> {
                            lockHeldDuringCall.set(
                                    Boolean.TRUE.equals(
                                            redis.hasKey(RedisKeys.orderLock(order.getId()))));
                            return GatewayPaymentObservation.unpaid(order.getOrderNo());
                        });

        TransitionResult result =
                pipeline.handle(query(OrderEvent.EXPIRE, order.getOrderNo(), "scanner"));

        assertThat(lockHeldDuringCall.get()).isFalse();
        assertThat(result.status()).isEqualTo(OrderState.EXPIRED);
    }

    @Test
    void orderLockIsReleasedWhenTheTransactionFails() {
        OrderEntity order = saveOrder(Instant.now().plusSeconds(300));
        InventoryReservationEntity reservation = new InventoryReservationEntity();
        reservation.setOrder(order);
        reservation.setItem(order.getItems().get(0));
        reservation.setSku(order.getItems().get(0).getSku());
        reservation.setQuantity(order.getItems().get(0).getQty());
        reservation.setStatus(InventoryService.STATUS_RESERVED);
        reservation.setShortfallQty(0);
        reservations.saveAndFlush(reservation);

        assertThatThrownBy(() -> pipeline.handle(payFailed(order.getOrderNo())))
                .isInstanceOf(IllegalStateException.class);

        var recovered = lock.tryLock(RedisKeys.orderLock(order.getId()), Duration.ofSeconds(1));
        assertThat(recovered).isPresent();
        recovered.ifPresent(DistributedLock.LockHandle::release);
    }

    private static TriggerCommand query(OrderEvent event, String orderNo, String actor) {
        return new TriggerCommand(event, orderNo, null, null, false, false, actor);
    }

    private static TriggerCommand payFailed(String orderNo) {
        return new TriggerCommand(OrderEvent.PAY_FAILED, orderNo, null, null, false, false, "webhook");
    }

    private OrderEntity saveOrder(Instant paymentTimeoutAt) {
        OrderEntity order = OrderFixtures.newPayingOrder("P-" + UUID.randomUUID());
        order.setPaymentTimeoutAt(paymentTimeoutAt);
        return orders.saveAndFlush(order);
    }
}
