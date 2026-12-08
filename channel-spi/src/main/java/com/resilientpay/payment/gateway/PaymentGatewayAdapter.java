package com.resilientpay.payment.gateway;

/**
 * A payment channel adapter registered with the router.
 *
 * <p>Implementations keep vendor DTOs, signatures, and error codes inside the adapter and expose
 * only the normalized {@link PaymentGatewayClient} contract to the core.
 */
public interface PaymentGatewayAdapter extends PaymentGatewayClient {

    /**
     * Returns the channel code this adapter serves.
     *
     * @return stable channel code, for example {@code jdpay} or {@code default}
     */
    String channel();
}
