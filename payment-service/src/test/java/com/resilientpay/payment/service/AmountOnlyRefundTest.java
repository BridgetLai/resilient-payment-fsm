package com.resilientpay.payment.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.resilientpay.payment.AbstractIntegrationTest;
import com.resilientpay.payment.domain.context.PaymentEventPayload;
import com.resilientpay.payment.domain.money.Money;
import com.resilientpay.payment.domain.order.OrderEvent;
import com.resilientpay.payment.domain.order.OrderLineMode;
import com.resilientpay.payment.domain.order.OrderState;
import com.resilientpay.payment.domain.order.TerminalType;
import com.resilientpay.payment.domain.refund.RefundSnapshot;
import com.resilientpay.payment.gateway.FakePaymentGateway;
import com.resilientpay.payment.persistence.entity.OrderEntity;
import com.resilientpay.payment.persistence.repository.OrderItemRepository;
import com.resilientpay.payment.persistence.repository.OrderRepository;
import com.resilientpay.payment.web.AuthPrincipal;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** Verifies that an amount-only order can be fully refunded through its synthetic item. */
class AmountOnlyRefundTest extends AbstractIntegrationTest {

    @Autowired OrderService orders;

    @Autowired PaymentService payments;

    @Autowired RefundService refunds;

    @Autowired OrderRepository orderRows;

    @Autowired OrderItemRepository orderItems;

    @Autowired FakePaymentGateway gateway;

    @BeforeEach
    void resetGateway() {
        gateway.reset();
    }

    @Test
    void p0_1_amountOnlyOrderCanBeFullyRefundedThroughItsSyntheticItem() {
        // Given
        String orderNo = "H5-" + UUID.randomUUID().toString().substring(0, 8);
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
                        10_000L,
                        "platform order",
                        List.of(),
                        "web-client",
                        "default");
        var created = orders.create(command);

        payments.onPaySuccess(
                new PaymentEventPayload(
                        UUID.randomUUID().toString(),
                        OrderEvent.PAY_SUCCESS,
                        "M001",
                        orderNo,
                        created.channelTxId(),
                        new Money("CNY", 10_000L),
                        Instant.now(),
                        null));

        OrderEntity paid = orderRows.findByOrderNo(orderNo).orElseThrow();
        long itemId = orderItems.findByOrderId(paid.getId()).get(0).getId();

        // When
        RefundSnapshot refund =
                refunds.initiateItemRefund(
                        orderNo,
                        itemId,
                        1,
                        false,
                        new AuthPrincipal(
                                "MERCHANT-H",
                                null,
                                null,
                                Set.of("refund:create"),
                                false,
                                TerminalType.H5));

        // Then
        assertThat(refund.amountMinor()).isEqualTo(10_000L);
        assertThat(orderRows.findByOrderNo(orderNo).orElseThrow().getStatus())
                .isEqualTo(OrderState.REFUNDING);
    }
}
