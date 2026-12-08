package com.resilientpay.payment.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Enables Spring's scheduled task infrastructure for outbox sweeping, stale payment scanning, and
 * reservation cleanup.
 */
@Configuration
@EnableScheduling
public class SchedulingConfig {
}
