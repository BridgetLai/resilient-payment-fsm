package com.resilientpay.payment;

import static org.assertj.core.api.Assertions.assertThat;

import com.resilientpay.payment.fsm.FsmEngine;
import java.time.Clock;
import java.time.ZoneOffset;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;

/**
 * Verifies that the application wiring exposes a UTC clock and a ready Flyway instance.
 */
class ApplicationWiringTest extends AbstractIntegrationTest {

    @Autowired
    private Clock clock;

    @Autowired
    private Flyway flyway;

    @Autowired
    private ApplicationContext context;

    @Test
    void clockIsUtcAndFlywayReady() {
        assertThat(clock.getZone()).isEqualTo(ZoneOffset.UTC);
        assertThat(flyway).isNotNull();
    }

    @Test
    void fsmEngineIsOneSharedSingletonBean() {
        assertThat(context.getBeanNamesForType(FsmEngine.class)).hasSize(1);

        FsmEngine first = context.getBean(FsmEngine.class);
        FsmEngine second = context.getBean(FsmEngine.class);

        assertThat(first).isSameAs(second);
    }
}
