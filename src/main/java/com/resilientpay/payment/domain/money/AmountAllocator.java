package com.resilientpay.payment.domain.money;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Allocates a paid amount across weighted items using exact {@code long} minor units.
 *
 * <p>The allocation is pro-rata: each weight receives its integer share of the paid amount, and the
 * rounding remainder is placed on the last positive-weight item. The returned shares always sum to
 * the paid amount exactly, so callers never lose or invent a minor unit.
 *
 * <p>This class is framework-free and side-effect-free.
 */
public final class AmountAllocator {

    private AmountAllocator() {}

    /**
     * Splits {@code paidAmountMinor} across the given weights.
     *
     * @param paidAmountMinor amount to split in minor currency units, zero or greater
     * @param weightsMinor positive integer weights; the list must not be empty
     * @return an immutable list of shares whose sum equals {@code paidAmountMinor}
     * @throws IllegalArgumentException if the paid amount is negative, the weight list is empty, or
     *     any weight is zero or negative
     * @throws ArithmeticException if the intermediate product or running sums overflow a
     *     {@code long}
     */
    public static List<Long> allocate(long paidAmountMinor, List<Long> weightsMinor) {
        Objects.requireNonNull(weightsMinor, "weightsMinor");
        if (paidAmountMinor < 0) {
            throw new IllegalArgumentException(
                    "paidAmountMinor must not be negative: " + paidAmountMinor);
        }
        if (weightsMinor.isEmpty()) {
            throw new IllegalArgumentException("weights must not be empty");
        }
        long totalWeight = 0;
        for (Long weight : weightsMinor) {
            if (weight == null) {
                throw new IllegalArgumentException("weight must not be null");
            }
            if (weight <= 0) {
                throw new IllegalArgumentException("weight must be positive: " + weight);
            }
            totalWeight = Math.addExact(totalWeight, weight);
        }

        List<Long> allocations = new ArrayList<>(weightsMinor.size());
        long allocatedMinor = 0;
        int lastPositiveIndex = -1;
        for (int i = 0; i < weightsMinor.size(); i++) {
            long weight = weightsMinor.get(i);
            long share = Math.multiplyExact(paidAmountMinor, weight) / totalWeight;
            allocations.add(share);
            allocatedMinor = Math.addExact(allocatedMinor, share);
            lastPositiveIndex = i;
        }

        long remainder = Math.subtractExact(paidAmountMinor, allocatedMinor);
        allocations.set(
                lastPositiveIndex, Math.addExact(allocations.get(lastPositiveIndex), remainder));
        return List.copyOf(allocations);
    }
}
