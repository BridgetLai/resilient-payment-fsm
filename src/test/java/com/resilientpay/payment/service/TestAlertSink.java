package com.resilientpay.payment.service;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Captures P1 alert codes raised by services and pipelines.
 *
 * <p>Tests assert on alert codes instead of reading logs. The shared fixture replaces the
 * production {@link LoggingAlertSink} with a {@code @Primary} bean in each test context.
 */
final class TestAlertSink implements AlertSink {

    private final List<String> codes = new CopyOnWriteArrayList<>();

    @Override
    public void raise(String code, Map<String, Object> detail) {
        codes.add(code);
    }

    boolean contains(String code) {
        return codes.contains(code);
    }

    List<String> codes() {
        return List.copyOf(codes);
    }

    void clear() {
        codes.clear();
    }
}
