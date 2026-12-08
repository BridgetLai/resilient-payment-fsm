package com.resilientpay.payment;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Base class for tests that need real MySQL and Redis instances.
 *
 * <p>The containers are declared {@code static}, started once in a static initializer, and shared
 * by every subclass in the JVM. They are deliberately not annotated with {@code @Container}: the
 * Testcontainers JUnit extension restarts static containers for each test class, which changes
 * their mapped ports while Spring's cached application context keeps the ports from the first
 * class.
 */
@SpringBootTest
public abstract class AbstractIntegrationTest {

    protected static final int REDIS_PORT = 6379;

    protected static final MySQLContainer<?> MYSQL =
            new MySQLContainer<>(DockerImageName.parse("mysql:8.0"))
                    .withDatabaseName("payment_fsm")
                    .withUsername("payment")
                    .withPassword("payment");

    protected static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
                    .withExposedPorts(REDIS_PORT);

    static {
        MYSQL.start();
        REDIS.start();
    }

    @DynamicPropertySource
    static void containerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(REDIS_PORT));
        // Background schedulers would race tests that seed and process rows deterministically.
        registry.add("audit.outbox.sweep-enabled", () -> "false");
        registry.add("payment.scheduler.enabled", () -> "false");
        registry.add("outbox.after-commit.async-enabled", () -> "false");
        registry.add("security.token-secret", () -> "test-token-secret");
        // Many Spring contexts share one MySQL container; keep each pool small so the server's
        // connection limit is not exhausted by idle pools from earlier test classes.
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> "4");
        registry.add("spring.datasource.hikari.minimum-idle", () -> "1");
    }
}
