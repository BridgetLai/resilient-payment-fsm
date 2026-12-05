package com.resilientpay.payment.outbox;

import com.resilientpay.payment.service.AlertSink;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Captures P1 alert codes raised by outbox processors so tests can assert on them.
 */
final class OutboxTestAlertSink implements AlertSink {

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
