package com.resilientpay.payment.service;

import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Logs high-priority alerts at ERROR level for operational capture.
 *
 * <p>This reference implementation does not integrate a paging provider; the log line carries the
 * alert code and structured detail so an external collector can route it.
 */
@Component
public class LoggingAlertSink implements AlertSink {

    private static final Logger log = LoggerFactory.getLogger(LoggingAlertSink.class);

    @Override
    public void raise(String code, Map<String, Object> detail) {
        log.error("P1 payment alert {} detail={}", code, detail);
    }
}
