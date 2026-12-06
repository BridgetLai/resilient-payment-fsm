package com.resilientpay.payment.inventory;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.stereotype.Component;

/**
 * Deterministic in-memory inventory adapter used by tests and the demo profile.
 *
 * <p>By default every command is accepted. Tests script a result per idempotency key; the client
 * records every request so assertions can verify the command mapping.
 */
@Component
public class FakeInventoryClient implements InventoryClient {

    private final ConcurrentMap<String, InventoryResult> scripts = new ConcurrentHashMap<>();
    private final List<InventoryRequest> requests = new CopyOnWriteArrayList<>();
    private final AtomicInteger reserveCalls = new AtomicInteger();
    private final AtomicInteger consumeCalls = new AtomicInteger();
    private final AtomicInteger releaseCalls = new AtomicInteger();

    @Override
    public InventoryResult reserve(InventoryRequest request) {
        reserveCalls.incrementAndGet();
        return record(request);
    }

    @Override
    public InventoryResult consume(InventoryRequest request) {
        consumeCalls.incrementAndGet();
        return record(request);
    }

    @Override
    public InventoryResult release(InventoryRequest request) {
        releaseCalls.incrementAndGet();
        return record(request);
    }

    /**
     * Scripts one result for an idempotency key.
     *
     * @param idempotencyKey command key
     * @param result result to return
     */
    public void script(String idempotencyKey, InventoryResult result) {
        scripts.put(idempotencyKey, result);
    }

    /** Returns every request received since the last reset. */
    public List<InventoryRequest> requests() {
        return List.copyOf(requests);
    }

    /** Returns the number of reserve calls. */
    public int reserveCalls() {
        return reserveCalls.get();
    }

    /** Returns the number of consume calls. */
    public int consumeCalls() {
        return consumeCalls.get();
    }

    /** Returns the number of release calls. */
    public int releaseCalls() {
        return releaseCalls.get();
    }

    /** Clears scripts, requests, and counters. */
    public void reset() {
        scripts.clear();
        requests.clear();
        reserveCalls.set(0);
        consumeCalls.set(0);
        releaseCalls.set(0);
    }

    private InventoryResult record(InventoryRequest request) {
        requests.add(request);
        return scripts.getOrDefault(request.idempotencyKey(), InventoryResult.accepted());
    }
}
