package com.resilientpay.payment.service;

import java.util.Map;

/**
 * Sink for high-priority operational alerts.
 *
 * <p>The pipeline and payment services raise an alert for every contradictory event, duplicate
 * charge, and invariant violation. Production wires a logging implementation; tests substitute a
 * capture so alert behaviour is observable without reading logs.
 */
public interface AlertSink {

    /** Alert code for a callback whose channel transaction id does not match the order. */
    String INVARIANT_TXID_MISMATCH = "INVARIANT_TXID_MISMATCH";

    /** Alert code for a callback that names an order the local system does not know. */
    String UNKNOWN_ORDER = "UNKNOWN_ORDER";

    /** Alert code for a callback whose merchant differs from the order's channel merchant. */
    String INVARIANT_MERCHANT_MISMATCH = "INVARIANT_MERCHANT_MISMATCH";

    /**
     * Raises one alert.
     *
     * @param code stable machine-readable alert code
     * @param detail structured context for operators
     */
    void raise(String code, Map<String, Object> detail);
}
