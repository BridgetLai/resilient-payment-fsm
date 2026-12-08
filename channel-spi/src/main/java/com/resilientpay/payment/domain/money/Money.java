package com.resilientpay.payment.domain.money;

import java.util.Objects;

/**
 * Immutable monetary amount held in the smallest currency unit.
 *
 * <p>Money never uses floating point: amounts are exact {@code long} minor units paired with an
 * ISO 4217 currency code. Arithmetic between different currencies is rejected.
 *
 * @param currency ISO 4217 currency code, for example {@code CNY}
 * @param amountMinor amount in the currency's smallest unit, for example fen for {@code CNY}
 */
public record Money(String currency, long amountMinor) implements Comparable<Money> {

    public Money {
        Objects.requireNonNull(currency, "currency");
        if (currency.isBlank()) {
            throw new IllegalArgumentException("currency must not be blank");
        }
    }

    /**
     * Adds another amount in the same currency.
     *
     * @param other the amount to add
     * @return the exact sum
     * @throws IllegalArgumentException if the currencies differ
     * @throws ArithmeticException if the sum overflows a {@code long}
     */
    public Money plus(Money other) {
        requireSameCurrency(other);
        return new Money(currency, Math.addExact(amountMinor, other.amountMinor));
    }

    /**
     * Subtracts another amount in the same currency.
     *
     * @param other the amount to subtract
     * @return the exact difference
     * @throws IllegalArgumentException if the currencies differ
     * @throws ArithmeticException if the difference overflows a {@code long}
     */
    public Money minus(Money other) {
        requireSameCurrency(other);
        return new Money(currency, Math.subtractExact(amountMinor, other.amountMinor));
    }

    /**
     * Reports whether this amount is exactly zero.
     *
     * @return {@code true} when {@code amountMinor == 0}
     */
    public boolean isZero() {
        return amountMinor == 0;
    }

    /**
     * Compares the amount with another amount in the same currency.
     *
     * @throws IllegalArgumentException if the currencies differ
     */
    @Override
    public int compareTo(Money other) {
        requireSameCurrency(other);
        return Long.compare(amountMinor, other.amountMinor);
    }

    private void requireSameCurrency(Money other) {
        Objects.requireNonNull(other, "other");
        if (!currency.equals(other.currency)) {
            throw new IllegalArgumentException(
                    "currency mismatch: " + currency + " vs " + other.currency);
        }
    }
}
