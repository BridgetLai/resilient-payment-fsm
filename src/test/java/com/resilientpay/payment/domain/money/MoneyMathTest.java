package com.resilientpay.payment.domain.money;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.resilientpay.payment.domain.order.OrderItemSnapshot;
import com.resilientpay.payment.domain.refund.RefundSnapshot;
import com.resilientpay.payment.domain.refund.RefundStatus;
import java.util.List;
import org.junit.jupiter.api.Test;

class MoneyMathTest {

    @Test
    void allocationSumAlwaysEqualsPaidAmount() {
        var allocated = AmountAllocator.allocate(12800, List.of(6400L, 6400L));
        assertThat(allocated).containsExactly(6400L, 6400L);
    }

    @Test
    void allocationPutsRemainderOnLastItem() {
        assertThat(AmountAllocator.allocate(100, List.of(1L, 1L, 1L)))
                .containsExactly(33L, 33L, 34L);
    }

    @Test
    void allocationDistributesProportionallyAndKeepsTheSumExact() {
        var allocated = AmountAllocator.allocate(1000, List.of(1L, 2L, 3L));

        assertThat(allocated).containsExactly(166L, 333L, 501L);
        assertThat(allocated.stream().mapToLong(Long::longValue).sum()).isEqualTo(1000L);
    }

    @Test
    void allocationGivesEverythingToASingleWeight() {
        assertThat(AmountAllocator.allocate(999, List.of(7L))).containsExactly(999L);
    }

    @Test
    void allocationOfZeroProducesZeros() {
        assertThat(AmountAllocator.allocate(0, List.of(1L, 1L)))
                .containsExactly(0L, 0L);
    }

    @Test
    void allocationRejectsNonPositiveWeights() {
        assertThatThrownBy(() -> AmountAllocator.allocate(100, List.of(0L, 1L)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("weight");
        assertThatThrownBy(() -> AmountAllocator.allocate(100, List.of(1L, -1L)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("weight");
    }

    @Test
    void allocationRejectsNonPositiveTotalWeight() {
        assertThatThrownBy(() -> AmountAllocator.allocate(100, List.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("weight");
    }

    @Test
    void allocationRejectsNegativePaidAmount() {
        assertThatThrownBy(() -> AmountAllocator.allocate(-1, List.of(1L)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("paidAmountMinor");
    }

    @Test
    void refundAmountScalesWithRefundableQuantity() {
        OrderItemSnapshot item = item(2, 12800L);

        assertThat(RefundMath.refundAmountForQty(item, 1)).isEqualTo(6400L);
        assertThat(RefundMath.refundAmountForQty(item, 2)).isEqualTo(12800L);
    }

    @Test
    void refundAmountForFullRefundableQuantityReturnsTheWholeRemainder() {
        OrderItemSnapshot item = item(3, 100L);

        assertThat(RefundMath.refundAmountForQty(item, 3)).isEqualTo(100L);
    }

    @Test
    void refundAmountFloorsPartialQuantitiesWithoutOverRefunding() {
        OrderItemSnapshot item = item(3, 100L);

        assertThat(RefundMath.refundAmountForQty(item, 1)).isEqualTo(33L);
        assertThat(RefundMath.refundAmountForQty(item, 2)).isEqualTo(66L);
    }

    @Test
    void refundAmountRejectsInvalidQuantities() {
        OrderItemSnapshot item = item(2, 12800L);

        assertThatThrownBy(() -> RefundMath.refundAmountForQty(item, 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("qty");
        assertThatThrownBy(() -> RefundMath.refundAmountForQty(item, -1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("qty");
        assertThatThrownBy(() -> RefundMath.refundAmountForQty(item, 3))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("qty");
    }

    @Test
    void refundAmountRejectsQuantityWhenNothingIsRefundable() {
        assertThatThrownBy(() -> RefundMath.refundAmountForQty(item(0, 0L), 1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("qty");
    }

    @Test
    void fullRefundRequiresNoInFlightRefundsAndZeroQuantities() {
        assertThat(RefundInvariants.isFullyRefunded(12800, List.of(settled(12800)),
                List.of(item(0)))).isTrue();
        assertThat(RefundInvariants.isFullyRefunded(12800, List.of(settled(12800)),
                List.of(item(1)))).isFalse();
    }

    @Test
    void fullRefundRequiresSettledTotalToEqualPaidAmount() {
        assertThat(RefundInvariants.isFullyRefunded(12800, List.of(settled(6400)),
                List.of(item(0)))).isFalse();
        assertThat(RefundInvariants.isFullyRefunded(12800, List.of(),
                List.of(item(0)))).isFalse();
    }

    @Test
    void fullRefundRejectsAnyInFlightRefund() {
        assertThat(RefundInvariants.isFullyRefunded(12800,
                List.of(settled(12800), inFlight(100)),
                List.of(item(0)))).isFalse();
    }

    @Test
    void fullRefundIgnoresRejectedAndWrittenOffRefunds() {
        assertThat(RefundInvariants.isFullyRefunded(12800,
                List.of(settled(12800), failed(500L, RefundStatus.REFUND_REJECTED)),
                List.of(item(0)))).isTrue();
        assertThat(RefundInvariants.isFullyRefunded(12800,
                List.of(settled(12800), failed(500L, RefundStatus.WRITTEN_OFF)),
                List.of(item(0)))).isTrue();
    }

    @Test
    void fullRefundRequiresEveryItemToHaveZeroRefundableQuantity() {
        assertThat(RefundInvariants.isFullyRefunded(12800, List.of(settled(12800)),
                List.of(item(0), item(0)))).isTrue();
        assertThat(RefundInvariants.isFullyRefunded(12800, List.of(settled(12800)),
                List.of(item(0), item(2)))).isFalse();
    }

    private static OrderItemSnapshot item(int refundableQty) {
        return item(refundableQty, refundableQty * 6400L);
    }

    private static OrderItemSnapshot item(int refundableQty, long refundableAmountMinor) {
        return new OrderItemSnapshot(
                501L, "SKU-1001", 2, 6400L, refundableQty, refundableAmountMinor, 1L);
    }

    private static RefundSnapshot settled(long amountMinor) {
        return new RefundSnapshot(
                1L, "RF-1", 1L, null, amountMinor, 0, RefundStatus.REFUND_SUCCESS, null, 1L);
    }

    private static RefundSnapshot inFlight(long amountMinor) {
        return new RefundSnapshot(
                2L, "RF-2", 1L, null, amountMinor, 0, RefundStatus.IN_FLIGHT, null, 1L);
    }

    private static RefundSnapshot failed(long amountMinor, RefundStatus status) {
        return new RefundSnapshot(
                3L, "RF-3", 1L, null, amountMinor, 0, status, "declined", 1L);
    }
}
