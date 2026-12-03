package com.resilientpay.payment.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableAsync;

/**
 * Enables asynchronous execution for after-commit outbox dispatch.
 */
@Configuration
@EnableAsync
public class AsyncConfig {
}
