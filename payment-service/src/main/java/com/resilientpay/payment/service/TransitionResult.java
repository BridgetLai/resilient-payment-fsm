package com.resilientpay.payment.service;

import com.resilientpay.payment.domain.order.OrderState;
import com.resilientpay.payment.fsm.TransitionDecision;
import com.resilientpay.payment.fsm.TransitionKind;
import com.resilientpay.payment.fsm.TransitionOutcome;
import java.util.Objects;

/**
 * Result of one pipeline trigger.
 *
 * <p>{@code duplicate} is true only for decisions that repeat a fact already recorded: an
 * {@link TransitionKind#IDEMPOTENT} decision or a {@link TransitionKind#DUPLICATE_PAYMENT_ALERT}.
 * A same-state {@code ACCEPT} such as rule 13a (another refund still in flight) is not a duplicate.
 *
 * @param status order state after the trigger
 * @param decision decision the FSM produced
 * @param duplicate whether the trigger repeated an already-recorded fact
 */
public record TransitionResult(
        OrderState status, TransitionDecision decision, boolean duplicate) {

    public TransitionResult {
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(decision, "decision");
    }

    /**
     * Builds a result and derives the duplicate flag from the decision kind.
     *
     * @param status order state after the trigger
     * @param decision decision the FSM produced
     * @return result with the duplicate flag derived from {@code decision.kind()}
     */
    public static TransitionResult of(OrderState status, TransitionDecision decision) {
        boolean duplicate =
                decision.kind() == TransitionKind.IDEMPOTENT
                        || decision.kind() == TransitionKind.DUPLICATE_PAYMENT_ALERT;
        return new TransitionResult(status, decision, duplicate);
    }

    /**
     * Rejects an operation whose FSM decision was a rejection.
     *
     * @throws InvalidTransitionException when the FSM rejected the event
     */
    public void requireAccepted() {
        if (decision.outcome() == TransitionOutcome.REJECT) {
            throw new InvalidTransitionException(decision.reason());
        }
    }
}
