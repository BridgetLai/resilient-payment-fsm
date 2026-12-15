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
        assertThat(tables).contains("t_order", "t_order_item", "t_refund_order", "t_gateway_outbox",
                "t_audit_outbox", "t_audit_log", "t_webhook_callback", "t_store_inventory",
                "t_inventory_reservation", "t_inventory_command");
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM information_schema.statistics WHERE table_name='t_order' AND index_name='uk_active_basket'",
                Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE() "
                        + "AND table_name IN ('t_audit_log', 't_webhook_callback') "
                        + "AND column_name = 'version' AND is_nullable = 'NO'",
                Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE() "
                        + "AND table_name = 't_audit_log' "
                        + "AND column_name IN ('event_id', 'occurred_at')",
                Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema = DATABASE() "
                        + "AND table_name = 't_audit_log' "
                        + "AND index_name = 'uk_audit_event_id' AND non_unique = 0",
                Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema = DATABASE() "
                        + "AND table_name = 't_audit_outbox' "
                        + "AND index_name = 'uk_audit_outbox_event_id' AND non_unique = 0",
                Integer.class)).isEqualTo(1);
    }

    @Test
    void p0_2_schemaContainsTenantAndTerminalContext() {
        // Given / When
        String channelMerchant = nullable("t_order", "channel_merchant_id");
        String terminalType = nullable("t_order", "terminal_type");
        String orderLineMode = nullable("t_order", "order_line_mode");
        String description = nullable("t_order", "description");

        // Then
        assertThat(channelMerchant).isEqualTo("NO");
        assertThat(terminalType).isEqualTo("NO");
        assertThat(orderLineMode).isEqualTo("NO");
        assertThat(description).isEqualTo("YES");
        assertThat(nullable("t_order", "store_id")).isEqualTo("YES");
        assertThat(nullable("t_order", "terminal_id")).isEqualTo("YES");
        assertThat(nullable("t_order", "basket_id")).isEqualTo("YES");
        assertThat(indexExists("t_order", "uk_order_no")).isTrue();
        assertThat(indexExists("t_order", "uk_active_basket")).isTrue();
    }

    private String nullable(String table, String column) {
        var values =
                jdbc.queryForList(
                        """
                        SELECT is_nullable
                          FROM information_schema.columns
                         WHERE table_schema = DATABASE()
                           AND table_name = ?
                           AND column_name = ?
                        """,
                        String.class,
                        table,
                        column);
        return values.isEmpty() ? null : values.get(0);
    }

    private boolean indexExists(String table, String index) {
        Integer count =
                jdbc.queryForObject(
                        """
                        SELECT COUNT(*)
                          FROM information_schema.statistics
                         WHERE table_schema = DATABASE()
                           AND table_name = ?
                           AND index_name = ?
                        """,
                        Integer.class,
                        table,
                        index);
        return count != null && count > 0;
    }
}
