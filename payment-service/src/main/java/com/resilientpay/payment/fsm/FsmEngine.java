package com.resilientpay.payment.fsm;

import com.resilientpay.payment.domain.context.TransitionContext;
import com.resilientpay.payment.domain.order.OrderEvent;
import com.resilientpay.payment.domain.order.OrderState;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Pure, table-driven order state machine.
 *
 * <p>Lookup by state and event is O(1). Guards on the matching rows are evaluated in registration
 * order and the first passing guard wins. The engine performs no I/O and holds no framework
 * dependencies.
 */
public final class FsmEngine {

    /** Reason returned when the state/event pair is not registered at all. */
    public static final String UNSUPPORTED = "UNSUPPORTED";

    /** Reason returned when a pair is registered but no guard accepts the context. */
    public static final String NO_MATCHING_GUARD = "NO_MATCHING_GUARD";

    private final Map<OrderState, Map<OrderEvent, List<Transition>>> transitions;

    /**
     * Creates an engine from a transition table.
     *
     * <p>The table is defensively copied so later mutation of the source cannot change decisions.
     *
     * @param transitions state to event to ordered transition rows
     */
    public FsmEngine(Map<OrderState, Map<OrderEvent, List<Transition>>> transitions) {
        Objects.requireNonNull(transitions, "transitions");
        this.transitions = immutableCopy(transitions);
    }

    /**
     * Decides how the order reacts to an event.
     *
     * @param state current order state
     * @param event incoming event
     * @param context immutable pre-lock context
     * @return immutable decision; never {@code null}
     */
    public TransitionDecision decide(
            OrderState state, OrderEvent event, TransitionContext context) {
        Objects.requireNonNull(state, "state");
        Objects.requireNonNull(event, "event");
        Objects.requireNonNull(context, "context");

        Map<OrderEvent, List<Transition>> byEvent = transitions.get(state);
        if (byEvent == null) {
            return TransitionDecision.reject(state, UNSUPPORTED);
        }
        List<Transition> candidates = byEvent.get(event);
        if (candidates == null) {
            return TransitionDecision.reject(state, UNSUPPORTED);
        }
        for (Transition transition : candidates) {
            if (transition.matches(context)) {
                if (transition.outcome() == TransitionOutcome.REJECT) {
                    return TransitionDecision.reject(state, transition.reason());
                }
                return new TransitionDecision(
                        transition.outcome(),
                        transition.kind(),
                        transition.target(),
                        transition.actions(),
                        transition.reason());
            }
        }
        return TransitionDecision.reject(state, NO_MATCHING_GUARD);
    }

    private static Map<OrderState, Map<OrderEvent, List<Transition>>> immutableCopy(
            Map<OrderState, Map<OrderEvent, List<Transition>>> source) {
        Map<OrderState, Map<OrderEvent, List<Transition>>> outer =
                new EnumMap<>(OrderState.class);
        source.forEach((state, byEvent) -> {
            Objects.requireNonNull(state, "state");
            Objects.requireNonNull(byEvent, "transitions for " + state);
            Map<OrderEvent, List<Transition>> inner = new EnumMap<>(OrderEvent.class);
            byEvent.forEach((event, rows) -> {
                Objects.requireNonNull(event, "event");
                Objects.requireNonNull(rows, "rows for " + state + "/" + event);
                inner.put(event, List.copyOf(rows));
            });
            outer.put(state, Collections.unmodifiableMap(inner));
        });
        return Collections.unmodifiableMap(outer);
    }
}
