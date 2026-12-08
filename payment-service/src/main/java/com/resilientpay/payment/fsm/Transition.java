package com.resilientpay.payment.fsm;

import com.resilientpay.payment.domain.context.TransitionContext;
import com.resilientpay.payment.domain.order.OrderEvent;
import com.resilientpay.payment.domain.order.OrderState;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;

/**
 * One row of the transition table.
 *
 * <p>Rows are evaluated in registration order and the first passing guard wins. Guards are pure
 * predicates over the pre-lock {@link TransitionContext}. {@code kind} is {@code null} only for
 * {@link TransitionOutcome#REJECT} rows.
 *
 * @param event event that triggers this row
 * @param guard pure predicate that must pass before the row applies
 * @param outcome transition outcome
 * @param target state to move to, or the current state for non-moves
 * @param kind semantic classification, {@code null} for rejections
 * @param actions immutable set of side effects
 * @param reason stable machine-readable reason
 */
public record Transition(
        OrderEvent event,
        Predicate<TransitionContext> guard,
        TransitionOutcome outcome,
        OrderState target,
        TransitionKind kind,
        Set<ActionType> actions,
        String reason) {

    public Transition {
        Objects.requireNonNull(event, "event");
        Objects.requireNonNull(guard, "guard");
        Objects.requireNonNull(outcome, "outcome");
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(actions, "actions");
        Objects.requireNonNull(reason, "reason");
        if (outcome != TransitionOutcome.REJECT) {
            Objects.requireNonNull(kind, "kind");
        }
        actions = Set.copyOf(actions);
    }

    /** Reports whether the guard passes for {@code context}. */
    public boolean matches(TransitionContext context) {
        return guard.test(context);
    }
}
