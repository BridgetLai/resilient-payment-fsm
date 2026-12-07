package com.resilientpay.payment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.resilientpay.payment.fsm.ActionType;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Verifies fail-fast registration and dispatch of business action handlers. */
class ActionHandlerRegistryTest {

    @Test
    void missingHandlerFailsFast() {
        assertThatThrownBy(() -> new ActionHandlerRegistry(List.of()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("No action handler");
    }

    @Test
    void duplicateHandlerFailsFast() {
        List<ActionHandler> handlers = new ArrayList<>(oneHandlerPerAction());
        handlers.add(new StubHandler(ActionType.RELEASE_INVENTORY));

        assertThatThrownBy(() -> new ActionHandlerRegistry(handlers))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Duplicate action handler");
    }

    @Test
    void executesTheHandlerRegisteredForTheAction() {
        List<ActionHandler> handlers = oneHandlerPerAction();
        ActionHandlerRegistry registry = new ActionHandlerRegistry(handlers);

        registry.execute(ActionType.RELEASE_INVENTORY, null);

        StubHandler release =
                handlers.stream()
                        .map(StubHandler.class::cast)
                        .filter(handler -> handler.type == ActionType.RELEASE_INVENTORY)
                        .findFirst()
                        .orElseThrow();
        assertThat(release.executions).isEqualTo(1);
    }

    private static List<ActionHandler> oneHandlerPerAction() {
        List<ActionHandler> handlers = new ArrayList<>();
        for (ActionType type : ActionType.values()) {
            handlers.add(new StubHandler(type));
        }
        return handlers;
    }

    private static final class StubHandler implements ActionHandler {

        private final ActionType type;
        private int executions;

        private StubHandler(ActionType type) {
            this.type = type;
        }

        @Override
        public ActionType type() {
            return type;
        }

        @Override
        public void execute(ActionContext context) {
            executions++;
        }
    }
}
