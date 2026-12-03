package com.resilientpay.payment.fsm;

import com.resilientpay.payment.domain.order.OrderState;
import java.util.Objects;
import java.util.Set;

/**
 * Immutable result of {@link FsmEngine#decide}.
 *
 * <p>{@code kind} is {@code null} when the outcome is {@link TransitionOutcome#REJECT}. The actions
 * set is always immutable, even when empty.
 *
 * @param outcome transition outcome
 * @param kind semantic classification, {@code null} for rejections
 * @param target state to move to, or the current state for same-state and rejected decisions
 * @param actions immutable set of side effects
 * @param reason stable machine-readable reason
 */
public record TransitionDecision(
        TransitionOutcome outcome,
        TransitionKind kind,
        OrderState target,
        Set<ActionType> actions,
        String reason) {

    public TransitionDecision {
        Objects.requireNonNull(outcome, "outcome");
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(actions, "actions");
        Objects.requireNonNull(reason, "reason");
        if (outcome != TransitionOutcome.REJECT) {
            Objects.requireNonNull(kind, "kind");
        }
        actions = Set.copyOf(actions);
    }

    /** Creates a rejection that keeps the order in {@code currentState}. */
    public static TransitionDecision reject(OrderState currentState, String reason) {
        return new TransitionDecision(
                TransitionOutcome.REJECT, null, currentState, Set.of(), reason);
    }
}
