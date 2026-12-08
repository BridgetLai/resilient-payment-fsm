package com.resilientpay.payment.config;

import com.resilientpay.payment.fsm.FsmEngine;
import com.resilientpay.payment.fsm.OrderTransitionTable;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Builds the one immutable order state machine shared by every consumer.
 *
 * <p>The transition table is constructed once at startup and never mutated. Registering the engine
 * as a singleton bean makes that sharing explicit instead of each consumer building its own copy.
 */
@Configuration
public class FsmConfig {

    @Bean
    public FsmEngine fsmEngine() {
        return new FsmEngine(new OrderTransitionTable().build());
    }
}
