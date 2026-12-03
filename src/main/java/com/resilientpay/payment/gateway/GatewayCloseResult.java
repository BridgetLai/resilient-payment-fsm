package com.resilientpay.payment.gateway;

import java.util.Objects;

/**
 * Normalized result of a gateway close-order request.
 *
 * <p>The vendor response is reduced to one of five outcomes so the outbox processor never has to
 * interpret provider-specific prose. {@link CloseOutcome#ALREADY_PAID} may carry a payment
 * observation, but the observation may be incomplete: when the provider does not return the paid
 * amount, {@link #payment()} is {@code null} or has a {@code null} amount, and the processor must
 * call {@link PaymentGatewayClient#queryPayment(String)} before feeding {@code PAY_SUCCESS}.
 *
 * @param outcome normalized close outcome
 * @param payment payment observation when the gateway reported the order as already paid;
 *     otherwise {@code null}
 */
public record GatewayCloseResult(CloseOutcome outcome, GatewayPaymentObservation payment) {

    public GatewayCloseResult {
        Objects.requireNonNull(outcome, "outcome");
    }

    /** Normalized close-order outcome. */
    public enum CloseOutcome {
        /** The gateway transaction was closed and no payment was captured. */
        CLOSED,
        /** The gateway transaction was already paid; the processor must confirm the amount. */
        ALREADY_PAID,
        /** The response is ambiguous; query the payment status before deciding. */
        NEEDS_QUERY,
        /** A transient failure that may succeed on retry. */
        RETRYABLE_FAILURE,
        /** A definitive rejection that must not consume retries. */
        NON_RETRYABLE_FAILURE
    }

    /**
     * Creates a confirmed close result.
     *
     * @return a {@link CloseOutcome#CLOSED} result
     */
    public static GatewayCloseResult closed() {
        return new GatewayCloseResult(CloseOutcome.CLOSED, null);
    }

    /**
     * Creates an already-paid result.
     *
     * @param payment payment observation, or {@code null} when the amount is unknown
     * @return an {@link CloseOutcome#ALREADY_PAID} result
     */
    public static GatewayCloseResult alreadyPaid(GatewayPaymentObservation payment) {
        return new GatewayCloseResult(CloseOutcome.ALREADY_PAID, payment);
    }

    /**
     * Creates a result that requires a status query before deciding.
     *
     * @return a {@link CloseOutcome#NEEDS_QUERY} result
     */
    public static GatewayCloseResult needsQuery() {
        return new GatewayCloseResult(CloseOutcome.NEEDS_QUERY, null);
    }

    /**
     * Creates a retryable failure result.
     *
     * @return a {@link CloseOutcome#RETRYABLE_FAILURE} result
     */
    public static GatewayCloseResult retryableFailure() {
        return new GatewayCloseResult(CloseOutcome.RETRYABLE_FAILURE, null);
    }

    /**
     * Creates a non-retryable failure result.
     *
     * @return a {@link CloseOutcome#NON_RETRYABLE_FAILURE} result
     */
    public static GatewayCloseResult nonRetryableFailure() {
        return new GatewayCloseResult(CloseOutcome.NON_RETRYABLE_FAILURE, null);
    }
}
