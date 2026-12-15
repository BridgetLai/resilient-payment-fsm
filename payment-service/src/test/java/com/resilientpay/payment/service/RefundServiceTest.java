package com.resilientpay.payment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.resilientpay.payment.AbstractIntegrationTest;
import com.resilientpay.payment.domain.context.ManualResolutionOutcome;
import com.resilientpay.payment.domain.context.RefundEventPayload;
import com.resilientpay.payment.domain.money.Money;
import com.resilientpay.payment.domain.order.OrderEvent;
import com.resilientpay.payment.domain.order.OrderState;
import com.resilientpay.payment.domain.refund.RefundFailureKind;
import com.resilientpay.payment.domain.refund.RefundSnapshot;
import com.resilientpay.payment.domain.refund.RefundStatus;
import com.resilientpay.payment.persistence.OrderFixtures;
import com.resilientpay.payment.persistence.entity.OrderEntity;
import com.resilientpay.payment.persistence.entity.OrderItemEntity;
import com.resilientpay.payment.persistence.entity.OutboxEventEntity;
import com.resilientpay.payment.persistence.entity.RefundOrderEntity;
import com.resilientpay.payment.persistence.repository.OrderItemRepository;
import com.resilientpay.payment.persistence.repository.OrderRepository;
import com.resilientpay.payment.persistence.repository.OutboxEventRepository;
import com.resilientpay.payment.persistence.repository.RefundOrderRepository;
import com.resilientpay.payment.web.AuthPrincipal;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

/**
 * Exercises item and abnormal refund initiation, settlement, failure, and manual resolution.
 *
 * <p>Orders and refunds are seeded directly through repositories so each test isolates one rule.
 * Every order number is unique because the Testcontainers database is shared across the JVM.
 */
class RefundServiceTest extends AbstractIntegrationTest {

    private static final long ORDER_AMOUNT_MINOR = 12800L;
    private static final long FIRST_ITEM_AMOUNT_MINOR = 4800L;
    private static final long SECOND_ITEM_AMOUNT_MINOR = 8000L;
    private static final String CURRENCY = "CNY";

    @Autowired RefundService refunds;

    @Autowired OrderRepository orders;

    @Autowired OrderItemRepository orderItems;

    @Autowired RefundOrderRepository refundRows;

    @Autowired OutboxEventRepository outbox;

    @Autowired TestAlertSink alerts;

    @BeforeEach
    void clearAlerts() {
        alerts.clear();
    }

    @Test
    void rule12_itemRefundDeductsQuantityAndAmountAndEnqueuesOutbox() {
        // Given
        OrderEntity order = paidOrder();
        OrderItemEntity first = order.getItems().get(0);
        OrderItemEntity second = order.getItems().get(1);

        // When
        RefundSnapshot refund =
                refunds.initiateItemRefund(order.getOrderNo(), first.getId(), 1, false, cashier());

        // Then
        assertThat(refund.status()).isEqualTo(RefundStatus.IN_FLIGHT);
        assertThat(refund.refundId()).isNotBlank();
        assertThat(refund.refundedQty()).isEqualTo(1);
        assertThat(refund.amountMinor()).isEqualTo(FIRST_ITEM_AMOUNT_MINOR);
        assertThat(refund.itemId()).isEqualTo(first.getId());
        assertThat(refund.orderId()).isEqualTo(order.getId().longValue());

        OrderItemEntity deducted = orderItems.findById(first.getId()).orElseThrow();
        assertThat(deducted.getRefundableQty()).isZero();
        assertThat(deducted.getRefundableAmountMinor()).isZero();
        OrderItemEntity untouched = orderItems.findById(second.getId()).orElseThrow();
        assertThat(untouched.getRefundableQty()).isEqualTo(2);
        assertThat(untouched.getRefundableAmountMinor()).isEqualTo(SECOND_ITEM_AMOUNT_MINOR);

        assertThat(reload(order).getStatus()).isEqualTo(OrderState.REFUNDING);

        RefundOrderEntity stored = refundRows.findByRefundId(refund.refundId()).orElseThrow();
        assertThat(stored.getStatus()).isEqualTo(RefundStatus.IN_FLIGHT);
        assertThat(stored.getAmountMinor()).isEqualTo(FIRST_ITEM_AMOUNT_MINOR);

        List<OutboxEventEntity> tasks = refundTasks(order);
        assertThat(tasks).hasSize(1);
        // The after-commit channel delivers the accepted refund and marks the row sent.
        assertThat(tasks.get(0).getStatus()).isEqualTo("SENT");
        assertThat(tasks.get(0).getPayload()).contains(refund.refundId());
    }

    @Test
    void rule12_overRefundIsRejectedWithoutMutation() {
        // Given
        OrderEntity order = paidOrder();
        OrderItemEntity second = order.getItems().get(1);

        // When / Then
        assertThatThrownBy(
                        () ->
                                refunds.initiateItemRefund(
                                        order.getOrderNo(), second.getId(), 3, false, cashier()))
                .isInstanceOf(OverRefundException.class);

        OrderItemEntity unchanged = orderItems.findById(second.getId()).orElseThrow();
        assertThat(unchanged.getRefundableQty()).isEqualTo(2);
        assertThat(unchanged.getRefundableAmountMinor()).isEqualTo(SECOND_ITEM_AMOUNT_MINOR);
        assertThat(reload(order).getStatus()).isEqualTo(OrderState.PAID);
        assertThat(refundRows.findByOrderId(order.getId())).isEmpty();
        assertThat(refundTasks(order)).isEmpty();
    }

    @Test
    void rule12_concurrentRefundsOnDifferentItemsBothSucceed() throws Exception {
        // Given
        OrderEntity order = paidOrder();
        OrderItemEntity first = order.getItems().get(0);
        OrderItemEntity second = order.getItems().get(1);

        // When
        try (var pool = Executors.newFixedThreadPool(2)) {
            var start = new CountDownLatch(1);
            var firstRefund =
                    pool.submit(
                            () -> {
                                start.await();
                                return refunds.initiateItemRefund(
                                        order.getOrderNo(), first.getId(), 1, false, cashier());
                            });
            var secondRefund =
                    pool.submit(
                            () -> {
                                start.await();
                                return refunds.initiateItemRefund(
                                        order.getOrderNo(), second.getId(), 1, false, cashier());
                            });
            start.countDown();

            assertThat(firstRefund.get().status()).isEqualTo(RefundStatus.IN_FLIGHT);
            assertThat(secondRefund.get().status()).isEqualTo(RefundStatus.IN_FLIGHT);
        }

        // Then
        assertThat(refundRows.findByOrderId(order.getId())).hasSize(2);
        assertThat(reload(order).getStatus()).isEqualTo(OrderState.REFUNDING);
        assertThat(orderItems.findById(first.getId()).orElseThrow().getRefundableQty()).isZero();
        OrderItemEntity partiallyRefunded = orderItems.findById(second.getId()).orElseThrow();
        assertThat(partiallyRefunded.getRefundableQty()).isEqualTo(1);
        assertThat(partiallyRefunded.getRefundableAmountMinor()).isEqualTo(4000L);
    }

    @Test
    void rule13f_duplicateSettlementCallbackIsIdempotent() {
        // Given
        SeededRefund fixture = refundingOrderWithItemRefund();
        RefundEventPayload callback =
                success(fixture.order(), fixture.refundId(), FIRST_ITEM_AMOUNT_MINOR);

        // When
        TransitionResult first = refunds.onRefundCallback(callback);
        TransitionResult duplicate = refunds.onRefundCallback(callback);

        // Then
        assertThat(first.status()).isEqualTo(OrderState.PARTIAL_REFUNDED);
        assertThat(first.duplicate()).isFalse();
        assertThat(duplicate.status()).isEqualTo(OrderState.PARTIAL_REFUNDED);
        assertThat(duplicate.duplicate()).isTrue();

        RefundOrderEntity settled = refundRows.findByRefundId(fixture.refundId()).orElseThrow();
        assertThat(settled.getStatus()).isEqualTo(RefundStatus.REFUND_SUCCESS);
        assertThat(settled.getSettledAmountMinor()).isEqualTo(FIRST_ITEM_AMOUNT_MINOR);
    }

    @Test
    void rule13e_abnormalPartialSettlementGoesManual() {
        // Given
        SeededRefund fixture = abnormalRefundingOrder();

        // When
        TransitionResult result =
                refunds.onRefundCallback(success(fixture.order(), fixture.refundId(), 3000L));

        // Then
        assertThat(result.status()).isEqualTo(OrderState.REFUND_MANUAL_REQUIRED);
        assertThat(alerts.contains("ABNORMAL_REFUND_SETTLED_PARTIAL")).isTrue();
    }

    @Test
    void rule13aAnd13b_allItemRefundsSettleToFullRefunded() {
        // Given
        OrderEntity order = paidOrder();
        OrderItemEntity first = order.getItems().get(0);
        OrderItemEntity second = order.getItems().get(1);
        RefundSnapshot firstRefund =
                refunds.initiateItemRefund(order.getOrderNo(), first.getId(), 1, false, cashier());
        RefundSnapshot secondRefund =
                refunds.initiateItemRefund(order.getOrderNo(), second.getId(), 2, false, cashier());

        // When
        TransitionResult afterFirst =
                refunds.onRefundCallback(
                        success(order, firstRefund.refundId(), firstRefund.amountMinor()));
        TransitionResult afterSecond =
                refunds.onRefundCallback(
                        success(order, secondRefund.refundId(), secondRefund.amountMinor()));

        // Then
        assertThat(afterFirst.status()).isEqualTo(OrderState.REFUNDING);
        assertThat(afterSecond.status()).isEqualTo(OrderState.FULL_REFUNDED);
        assertThat(reload(order).getStatus()).isEqualTo(OrderState.FULL_REFUNDED);
    }

    @Test
    void p0_2_refundCallbackMerchantMustMatchTheChannelMerchant() {
        // Given
        SeededRefund fixture = refundingOrderWithItemRefund();
        RefundEventPayload spoofed =
                new RefundEventPayload(
                        UUID.randomUUID().toString(),
                        OrderEvent.REFUND_CALLBACK_SUCCESS,
                        "TENANT-OTHER",
                        fixture.order().getOrderNo(),
                        fixture.refundId(),
                        new Money(fixture.order().getCurrency(), FIRST_ITEM_AMOUNT_MINOR),
                        null,
                        Instant.now());

        // When / Then
        assertThatThrownBy(() -> refunds.onRefundCallback(spoofed))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("merchant");
        assertThat(reload(fixture.order()).getStatus()).isEqualTo(OrderState.REFUNDING);
        RefundOrderEntity unchanged =
                refundRows.findByRefundId(fixture.refundId()).orElseThrow();
        assertThat(unchanged.getStatus()).isEqualTo(RefundStatus.IN_FLIGHT);
        assertThat(alerts.contains(AlertSink.INVARIANT_MERCHANT_MISMATCH)).isTrue();
    }

    @Test
    void rule13_refundCallbackWhilePayingKeepsStateAndAlerts() {
        // Given
        OrderEntity order = orders.saveAndFlush(newOrder(OrderState.PAYING));

        // When
        TransitionResult result =
                refunds.onRefundCallback(success(order, "RF-orphan", FIRST_ITEM_AMOUNT_MINOR));

        // Then
        assertThat(result.status()).isEqualTo(OrderState.PAYING);
        assertThat(reload(order).getStatus()).isEqualTo(OrderState.PAYING);
        assertThat(alerts.contains("REFUND_CALLBACK_UNMATCHED")).isTrue();
    }

    @Test
    void rule13_unknownRefundIdChangesNoStateAndAlerts() {
        // Given
        SeededRefund fixture = refundingOrderWithItemRefund();

        // When
        TransitionResult result =
                refunds.onRefundCallback(success(fixture.order(), "unknown-refund", 4800L));

        // Then
        assertThat(result.status()).isEqualTo(OrderState.REFUNDING);
        assertThat(result.duplicate()).isFalse();
        assertThat(alerts.contains("REFUND_CALLBACK_UNMATCHED")).isTrue();
        assertThat(refundRows.findByRefundId(fixture.refundId()).orElseThrow().getStatus())
                .isEqualTo(RefundStatus.IN_FLIGHT);
    }

    @Test
    void rule14a_retryableRefundFailureKeepsOrderRefunding() {
        // Given
        SeededRefund fixture = refundingOrderWithItemRefund();

        // When
        TransitionResult result =
                refunds.onRefundCallback(
                        failure(
                                fixture.order(),
                                fixture.refundId(),
                                "00006",
                                RefundFailureKind.RETRYABLE));

        // Then
        assertThat(result.status()).isEqualTo(OrderState.REFUNDING);
        RefundOrderEntity inFlight = refundRows.findByRefundId(fixture.refundId()).orElseThrow();
        assertThat(inFlight.getStatus()).isEqualTo(RefundStatus.IN_FLIGHT);
        assertThat(inFlight.getFailureCode()).isEqualTo("00006");
    }

    @Test
    void rule14b_nonRetryableRefundRejectionGoesManual() {
        // Given
        SeededRefund fixture = refundingOrderWithItemRefund();

        // When
        TransitionResult result =
                refunds.onRefundCallback(
                        failure(
                                fixture.order(),
                                fixture.refundId(),
                                "00002",
                                RefundFailureKind.NON_RETRYABLE));

        // Then
        assertThat(result.status()).isEqualTo(OrderState.REFUND_MANUAL_REQUIRED);
        RefundOrderEntity rejected = refundRows.findByRefundId(fixture.refundId()).orElseThrow();
        assertThat(rejected.getStatus()).isEqualTo(RefundStatus.REFUND_REJECTED);
        assertThat(rejected.getFailureCode()).isEqualTo("00002");
    }

    @Test
    void rule14_failureKindDrivesRetryabilityInsteadOfVendorCode() {
        // Given
        SeededRefund retryable = refundingOrderWithItemRefund();
        SeededRefund nonRetryable = refundingOrderWithItemRefund();

        // When
        TransitionResult retry =
                refunds.onRefundCallback(
                        failure(
                                retryable.order(),
                                retryable.refundId(),
                                "00002",
                                RefundFailureKind.RETRYABLE));
        TransitionResult manual =
                refunds.onRefundCallback(
                        failure(
                                nonRetryable.order(),
                                nonRetryable.refundId(),
                                "00006",
                                RefundFailureKind.NON_RETRYABLE));

        // Then
        assertThat(retry.status()).isEqualTo(OrderState.REFUNDING);
        assertThat(manual.status()).isEqualTo(OrderState.REFUND_MANUAL_REQUIRED);
    }

    @Test
    void rule15b_completedManualResolutionMovesToFullRefunded() {
        // Given
        SeededRefund fixture = manualRequiredWithSettledRefund();

        // When
        TransitionResult result =
                refunds.manualResolve(
                        fixture.order().getOrderNo(),
                        ManualResolutionOutcome.REFUND_COMPLETED,
                        "settled in the merchant portal",
                        null,
                        finance());

        // Then
        assertThat(result.status()).isEqualTo(OrderState.FULL_REFUNDED);
        assertThat(reload(fixture.order()).getStatus()).isEqualTo(OrderState.FULL_REFUNDED);
    }

    private OrderEntity paidOrder() {
        return orders.saveAndFlush(newOrder(OrderState.PAID));
    }

    private OrderEntity newOrder(OrderState status) {
        String orderNo = "R-" + UUID.randomUUID();
        OrderEntity order = OrderFixtures.newPayingOrder(orderNo);
        order.setStatus(status);
        order.setPaidAmountMinor(ORDER_AMOUNT_MINOR);
        order.setChannelTxId("tx-" + orderNo);
        order.setPaymentTimeoutAt(Instant.now().plusSeconds(300));
        return order;
    }

    private SeededRefund refundingOrderWithItemRefund() {
        OrderEntity order = newOrder(OrderState.REFUNDING);
        OrderItemEntity first = order.getItems().get(0);
        first.setRefundableQty(0);
        first.setRefundableAmountMinor(0L);

        RefundOrderEntity refund =
                buildRefund(
                        "RF-" + order.getOrderNo(),
                        first,
                        FIRST_ITEM_AMOUNT_MINOR,
                        1,
                        RefundStatus.IN_FLIGHT);
        order.addRefund(refund);
        orders.saveAndFlush(order);
        return new SeededRefund(order, first, refund.getRefundId());
    }

    private SeededRefund abnormalRefundingOrder() {
        OrderEntity order = newOrder(OrderState.ABNORMAL_REFUNDING);
        zeroRefundableItems(order);

        RefundOrderEntity refund =
                buildRefund(
                        "ABN-" + order.getOrderNo(),
                        null,
                        ORDER_AMOUNT_MINOR,
                        0,
                        RefundStatus.IN_FLIGHT);
        order.addRefund(refund);
        orders.saveAndFlush(order);
        return new SeededRefund(order, null, refund.getRefundId());
    }

    private SeededRefund manualRequiredWithSettledRefund() {
        OrderEntity order = newOrder(OrderState.REFUND_MANUAL_REQUIRED);
        zeroRefundableItems(order);

        RefundOrderEntity refund =
                buildRefund(
                        "ABN-" + order.getOrderNo(),
                        null,
                        ORDER_AMOUNT_MINOR,
                        0,
                        RefundStatus.REFUND_SUCCESS);
        refund.setSettledAmountMinor(ORDER_AMOUNT_MINOR);
        order.addRefund(refund);
        orders.saveAndFlush(order);
        return new SeededRefund(order, null, refund.getRefundId());
    }

    private static void zeroRefundableItems(OrderEntity order) {
        for (OrderItemEntity item : order.getItems()) {
            item.setRefundableQty(0);
            item.setRefundableAmountMinor(0L);
        }
    }

    private static RefundOrderEntity buildRefund(
            String refundId,
            OrderItemEntity item,
            long amountMinor,
            int refundedQty,
            RefundStatus status) {
        RefundOrderEntity refund = new RefundOrderEntity();
        refund.setRefundId(refundId);
        refund.setItem(item);
        refund.setAmountMinor(amountMinor);
        refund.setRefundedQty(refundedQty);
        refund.setStatus(status);
        return refund;
    }

    private RefundEventPayload success(OrderEntity order, String refundId, long settledAmountMinor) {
        return new RefundEventPayload(
                UUID.randomUUID().toString(),
                OrderEvent.REFUND_CALLBACK_SUCCESS,
                order.getMerchantId(),
                order.getOrderNo(),
                refundId,
                new Money(order.getCurrency(), settledAmountMinor),
                null,
                Instant.now());
    }

    private RefundEventPayload failure(
            OrderEntity order,
            String refundId,
            String failureCode,
            RefundFailureKind failureKind) {
        return new RefundEventPayload(
                UUID.randomUUID().toString(),
                OrderEvent.REFUND_CALLBACK_FAILED,
                order.getMerchantId(),
                order.getOrderNo(),
                refundId,
                null,
                failureCode,
                Instant.now(),
                failureKind);
    }

    private List<OutboxEventEntity> refundTasks(OrderEntity order) {
        return outbox.findByAggregateTypeAndAggregateId(
                        "ORDER", Long.toString(order.getId()))
                .stream()
                .filter(row -> "REFUND".equals(row.getTaskType()))
                .toList();
    }

    private OrderEntity reload(OrderEntity order) {
        return orders.findById(order.getId()).orElseThrow();
    }

    private AuthPrincipal cashier() {
        return new AuthPrincipal("M001", "S001", "T01", Set.of("refund:create"), false);
    }

    private AuthPrincipal finance() {
        return new AuthPrincipal("M001", null, null, Set.of("refund:resolve"), false);
    }

    private record SeededRefund(OrderEntity order, OrderItemEntity item, String refundId) {}

    /** Replaces the production alert sink with the shared capture used by refund tests. */
    @TestConfiguration
    static class AlertCaptureConfiguration {

        @Bean
        @Primary
        TestAlertSink testAlertSink() {
            return new TestAlertSink();
        }
    }
}
