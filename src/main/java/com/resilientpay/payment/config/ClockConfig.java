package com.resilientpay.payment.config;

import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Provides the single application clock.
 *
 * <p>All time-dependent logic depends on this bean so tests can replace it with a controllable
 * clock. The production clock is always UTC; no business code uses the system default zone.
 */
@Configuration
public class ClockConfig {

    @Bean
    public Clock clock() {
        return Clock.systemUTC();
    }
}
