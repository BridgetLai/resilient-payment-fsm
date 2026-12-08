package com.resilientpay.payment.gateway;

/**
 * Scriptable payment outcomes for the deterministic fake gateway.
 *
 * <p>The enum adds {@link #PAY_FAILED} on top of the gateway observation statuses so tests can
 * use the same vocabulary as the payment lifecycle. A failed payment attempt is observed at the
 * gateway as unpaid, so {@link #PAY_FAILED} scripts an {@code UNPAID} observation.
 */
public enum GatewayScenario {
    PAID,
    UNPAID,
    CLOSED,
    UNREACHABLE,
    PAY_FAILED
}
