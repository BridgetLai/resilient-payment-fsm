package com.resilientpay.payment.web;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Stable JSON error envelope.
 *
 * @param code machine-readable error code
 * @param message human-readable message
 * @param traceId request identifier
 * @param details structured, non-sensitive context
 */
public record ApiError(String code, String message, String traceId, Map<String, Object> details) {

    public ApiError {
        details =
                details == null
                        ? Map.of()
                        : Collections.unmodifiableMap(new LinkedHashMap<>(details));
    }
}
