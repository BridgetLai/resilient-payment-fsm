package com.resilientpay.payment.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import com.resilientpay.payment.AbstractIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Verifies that the Flyway baseline migration creates the persistence schema the application
 * depends on, including the active-basket uniqueness guard.
 */
class SchemaMigrationTest extends AbstractIntegrationTest {

    @Autowired
    JdbcTemplate jdbc;

    @Test
    void schemaContainsCoreTablesAndBasketGuard() {
        var tables = jdbc.queryForList(
                "SELECT table_name FROM information_schema.tables WHERE table_schema = DATABASE()",
                String.class);
        assertThat(tables).contains("t_order", "t_order_item", "t_refund_order", "t_outbox_event",
                "t_audit_log", "t_webhook_callback", "t_store_inventory",
                "t_inventory_reservation", "t_inventory_command");
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM information_schema.statistics WHERE table_name='t_order' AND index_name='uk_active_basket'",
                Integer.class)).isEqualTo(1);
    }
}
