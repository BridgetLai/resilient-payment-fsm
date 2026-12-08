package com.resilientpay.payment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.resilientpay.payment.AbstractIntegrationTest;
import com.resilientpay.payment.domain.order.OrderState;
import com.resilientpay.payment.persistence.entity.AuditLogEntity;
import com.resilientpay.payment.persistence.repository.AuditLogRepository;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Verifies that audit rows are durable and independent of the business transaction. */
class AuditServiceTest extends AbstractIntegrationTest {

    @Autowired AuditService audit;

    @Autowired AuditLogRepository audits;

    @Autowired PlatformTransactionManager transactionManager;

    @Autowired ObjectMapper json;

    @Autowired JdbcTemplate jdbc;

    @Test
    void acceptedAuditIsWrittenToTheBusinessTransactionOutbox() {
        // Given
        TransactionTemplate tx = new TransactionTemplate(transactionManager);

        // When / Then
        assertThatThrownBy(
                        () ->
                                tx.executeWithoutResult(
                                        status -> {
                                            audit.record(
                                                    4,
                                                    "PAY_SUCCESS",
                                                    OrderState.PAYING,
                                                    OrderState.PAID,
                                                    "APPLIED",
                                                    "cashier-7",
                                                    Map.of("channelTxId", "tx-4"));
                                            assertThat(outboxCount(4)).isEqualTo(1);
                                            throw new IllegalStateException("rollback");
                                        }))
                .isInstanceOf(IllegalStateException.class);

        assertThat(outboxCount(4)).isZero();
    }

    @Test
    void rejectedAuditSurvivesOuterRollback() throws Exception {
        TransactionTemplate tx = new TransactionTemplate(transactionManager);

        assertThatThrownBy(
                        () ->
                                tx.executeWithoutResult(
                                        status -> {
                                            audit.recordRejected(
                                                    1,
                                                    "PAY_SUCCESS",
                                                    "INVALID_TRANSITION",
                                                    Map.of("tx", "x"));
                                            throw new IllegalStateException("boom");
                                        }))
                .isInstanceOf(IllegalStateException.class);

        List<AuditLogEntity> rows = audits.findByOrderId(1);
        assertThat(rows).hasSize(1);
        AuditLogEntity row = rows.get(0);
        assertThat(row.getEventType()).isEqualTo("PAY_SUCCESS");
        assertThat(row.getOutcome()).isEqualTo("INVALID_TRANSITION");
        assertThat(row.getFromState()).isNull();
        assertThat(row.getToState()).isNull();
        assertThat(json.readTree(row.getDetail()).get("tx").asText()).isEqualTo("x");
    }

    @Test
    void recordPersistsStatesActorAndSerializedDetail() throws Exception {
        audit.record(
                2,
                "PAY_SUCCESS",
                OrderState.PAYING,
                OrderState.PAID,
                "APPLIED",
                "cashier-7",
                Map.of("channelTxId", "tx-123", "paidAmountMinor", 500L));

        List<AuditLogEntity> rows = audits.findByOrderId(2);
        assertThat(rows).hasSize(1);
        AuditLogEntity row = rows.get(0);
        assertThat(row.getAggregateType()).isEqualTo(AuditLogRepository.ORDER_AGGREGATE_TYPE);
        assertThat(row.getEventType()).isEqualTo("PAY_SUCCESS");
        assertThat(row.getFromState()).isEqualTo("PAYING");
        assertThat(row.getToState()).isEqualTo("PAID");
        assertThat(row.getOutcome()).isEqualTo("APPLIED");
        assertThat(row.getActor()).isEqualTo("cashier-7");
        var detail = json.readTree(row.getDetail());
        assertThat(detail.get("channelTxId").asText()).isEqualTo("tx-123");
        assertThat(detail.get("paidAmountMinor").asLong()).isEqualTo(500L);
    }

    @Test
    void serializationFailureDoesNotEscapeIntoTheBusinessPath() {
        assertThatCode(
                        () ->
                                audit.record(
                                        3,
                                        "PAY_SUCCESS",
                                        OrderState.PAYING,
                                        OrderState.PAID,
                                        "APPLIED",
                                        "cashier-7",
                                        Map.of("bad", new ExplodingDetail())))
                .doesNotThrowAnyException();

        assertThat(audits.findByOrderId(3)).isEmpty();
    }

    private int outboxCount(long orderId) {
        Integer count =
                jdbc.queryForObject(
                        "SELECT COUNT(*) FROM t_audit_outbox WHERE aggregate_id = ?",
                        Integer.class,
                        Long.toString(orderId));
        return count == null ? 0 : count;
    }

    /** Fails during Jackson serialization so the audit failure path can be exercised. */
    static final class ExplodingDetail {

        public String getValue() {
            throw new IllegalStateException("boom");
        }
    }
}
