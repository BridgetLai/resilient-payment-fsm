package com.resilientpay.payment;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.ZoneOffset;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Verifies that the application wiring exposes a UTC clock and a ready Flyway instance.
 */
class ApplicationWiringTest extends AbstractIntegrationTest {

    @Autowired
    private Clock clock;

    @Autowired
    private Flyway flyway;

    @Test
    void clockIsUtcAndFlywayReady() {
        assertThat(clock.getZone()).isEqualTo(ZoneOffset.UTC);
        assertThat(flyway).isNotNull();
    }
}
