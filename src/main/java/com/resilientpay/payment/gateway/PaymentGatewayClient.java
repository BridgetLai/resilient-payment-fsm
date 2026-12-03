package com.resilientpay.payment.gateway;

/**
 * Port for the external payment gateway.
 *
 * <p>The application never talks to a provider SDK directly. Every provider response is
 * normalised by an adapter into these result records, so the FSM and outbox processors depend on
 * one small contract. The deterministic {@link FakePaymentGateway} is the default adapter in this
 * repository; real provider adapters are out of scope.
 *
 * <p>Implementations must treat {@link RefundCommand#refundId()} as the gateway idempotency key
 * and must not perform provider calls while an order lock is held.
 */
public interface PaymentGatewayClient {

    /**
     * Submits an order for payment and returns the synchronous payment-code result.
     *
     * <p>{@link InitiatePaymentCommand#orderNo()} is the idempotency key: a repeated submission
     * for the same merchant order must return the same channel transaction id and must never
     * create a second gateway transaction. The call is made before the order lock is taken and
     * never from inside the payment transaction.
     *
     * @param command submission carrying the order number, amount, and currency
     * @return normalized initiation result
     */
    GatewayInitiationResult initiatePayment(InitiatePaymentCommand command);

    /**
     * Queries the provider for the current state of an order payment.
     *
     * <p>A timeout or connection error is normalised to
     * {@link com.resilientpay.payment.domain.order.ObservationStatus#UNREACHABLE}, never to an
     * unpaid result.
     *
     * @param orderNo merchant order number
     * @return the payment observation
     */
    GatewayPaymentObservation queryPayment(String orderNo);

    /**
     * Requests that the provider close an open payment transaction.
     *
     * <p>An ambiguous response maps to
     * {@link GatewayCloseResult.CloseOutcome#NEEDS_QUERY}; the caller must query the payment
     * status before treating the transaction as closed.
     *
     * @param orderNo merchant order number
     * @return the normalized close result
     */
    GatewayCloseResult closeOrder(String orderNo);

    /**
     * Submits a refund request. The result reports acceptance only, never settlement.
     *
     * @param command refund command carrying the gateway idempotency key
     * @return the normalized refund submission result
     */
    GatewayRefundResult refund(RefundCommand command);

    /**
     * Queries the provider for the state of a previously submitted refund.
     *
     * @param refundId refund id used as the gateway idempotency key
     * @return the refund observation
     */
    GatewayRefundObservation queryRefund(String refundId);
}
