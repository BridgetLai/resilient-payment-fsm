package com.resilientpay.payment.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.resilientpay.payment.domain.money.Money;
import com.resilientpay.payment.domain.order.OrderEvent;
import com.resilientpay.payment.domain.order.OrderItemSnapshot;
import com.resilientpay.payment.domain.order.OrderSnapshot;
import com.resilientpay.payment.domain.order.OrderState;
import com.resilientpay.payment.domain.refund.RefundSnapshot;
import com.resilientpay.payment.domain.refund.RefundStatus;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class DomainModelTest {

    @Test
    void moneyAddsAndSubtractsExactly() {
        assertThat(new Money("CNY", 12800).minus(new Money("CNY", 4800)))
                .isEqualTo(new Money("CNY", 8000));
    }

    @Test
    void moneyRejectsCurrencyMismatch() {
        assertThatThrownBy(() -> new Money("CNY", 12800).plus(new Money("USD", 100)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("currency");
        assertThatThrownBy(() -> new Money("CNY", 12800).minus(new Money("USD", 100)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("currency");
    }

    @Test
    void moneyComparesAmountsWithinTheSameCurrency() {
        assertThat(new Money("CNY", 4800)).isLessThan(new Money("CNY", 12800));
        assertThat(new Money("CNY", 0).isZero()).isTrue();
    }

    @Test
    void everyOrderStateHasAnEventEntryPoint() {
        assertThat(OrderState.values()).hasSize(12);
        assertThat(OrderEvent.values())
                .contains(
                        OrderEvent.PAY_SUCCESS,
                        OrderEvent.FORCE_CLOSE,
                        OrderEvent.STATUS_CHECK,
                        OrderEvent.RECONCILE_CONFIRMED_UNPAID);
    }

    @Test
    void snapshotsHoldDefensiveImmutableLists() {
        var items = new ArrayList<OrderItemSnapshot>();
        var refunds = new ArrayList<RefundSnapshot>();
        var order = new OrderSnapshot(
                1L,
                "S001-T07-20261203-0001",
                "M001",
                "default",
                "S001",
                "T07",
                "B001",
                "CNY",
                12800L,
                null,
                "tx-1",
                OrderState.PAYING,
                1L,
                false,
                false,
                Instant.parse("2026-12-03T10:15:00Z"),
                null,
                items,
                refunds,
                "M001",
                com.resilientpay.payment.domain.order.TerminalType.POS,
                com.resilientpay.payment.domain.order.OrderLineMode.SKU_LINES,
                null);

        items.add(new OrderItemSnapshot(501L, "SKU-1001", 2, 6400L, 2, 12800L, 1L));
        refunds.add(new RefundSnapshot(
                1L, "RF-1", 1L, null, 4800L, 0, RefundStatus.IN_FLIGHT, null, 1L));

        assertThat(order.items()).isEmpty();
        assertThat(order.refunds()).isEmpty();
        assertThatThrownBy(() -> order.items().add(null))
                .isInstanceOf(UnsupportedOperationException.class);
    }
}
