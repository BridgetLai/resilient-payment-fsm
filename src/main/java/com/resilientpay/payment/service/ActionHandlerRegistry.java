package com.resilientpay.payment.service;

import com.resilientpay.payment.fsm.ActionType;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * Dispatches FSM actions to exactly one registered handler.
 *
 * <p>Every {@link ActionType} must have a handler; a missing or duplicate handler fails at
 * startup instead of being silently skipped at runtime.
 */
@Component
class ActionHandlerRegistry {

    private final Map<ActionType, ActionHandler> handlers;

    ActionHandlerRegistry(List<ActionHandler> handlers) {
        Map<ActionType, ActionHandler> byType = new EnumMap<>(ActionType.class);
        for (ActionHandler handler : handlers) {
            ActionHandler previous = byType.put(handler.type(), handler);
            if (previous != null) {
                throw new IllegalStateException(
                        "Duplicate action handler for " + handler.type());
            }
        }
        for (ActionType type : ActionType.values()) {
            if (!byType.containsKey(type)) {
                throw new IllegalStateException("No action handler for " + type);
            }
        }
        this.handlers = Map.copyOf(byType);
    }

    /**
     * Executes one action.
     *
     * @param type action to execute
     * @param context decision context
     */
    void execute(ActionType type, ActionContext context) {
        handlers.get(type).execute(context);
    }
}
