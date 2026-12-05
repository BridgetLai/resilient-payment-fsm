package com.resilientpay.payment.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.TaskExecutor;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

/**
 * Enables asynchronous execution for after-commit outbox dispatch.
 */
@Configuration
@EnableAsync
public class AsyncConfig {

    /**
     * Executor used for the first outbox delivery attempt.
     *
     * <p>Running the attempt off the request thread lets the pipeline release its order lock before
     * a follow-up task re-enters the same order.
     *
     * @return bounded executor for after-commit delivery
     */
    @Bean(name = "outboxDispatcherExecutor")
    public TaskExecutor outboxDispatcherExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(4);
        executor.setQueueCapacity(200);
        executor.setThreadNamePrefix("outbox-dispatch-");
        executor.initialize();
        return executor;
    }
}
