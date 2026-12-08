package com.resilientpay.payment.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.resilientpay.payment.domain.order.OrderState;
import com.resilientpay.payment.persistence.entity.AuditLogEntity;
import com.resilientpay.payment.persistence.repository.AuditLogRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.interceptor.TransactionAspectSupport;

/**
 * Writes durable audit facts for order decisions.
 *
 * <p>Accepted transitions write a pending audit intent in the caller's business transaction and are
 * materialised asynchronously by {@link AuditOutboxRelay}. Rejected transitions have no business
 * change to commit, so they write {@code t_audit_log} directly in a {@code REQUIRES_NEW}
 * transaction that survives a caller rollback. Audit is best-effort: a serialization or persistence
 * failure is logged and counted, and never escapes into the business path.
 */
@Service
public class AuditService {

    private static final Logger log = LoggerFactory.getLogger(AuditService.class);

    private static final String FAILURE_COUNTER = "payment.audit.failures";

    private final AuditLogRepository audits;
    private final AuditOutboxWriter outboxWriter;
    private final ObjectMapper objectMapper;
    private final MeterRegistry meterRegistry;
    private final Clock clock;

    public AuditService(
            AuditLogRepository audits,
            AuditOutboxWriter outboxWriter,
            ObjectMapper objectMapper,
            MeterRegistry meterRegistry,
            Clock clock) {
        this.audits = audits;
        this.outboxWriter = outboxWriter;
        this.objectMapper = objectMapper;
        this.meterRegistry = meterRegistry;
        this.clock = clock;
    }

    /**
     * Records an accepted transition as an audit intent in the caller's transaction.
     *
     * @param orderId order the decision belongs to
     * @param event event name from the FSM contract
     * @param from state before the decision, or {@code null} when not applicable
     * @param to state after the decision, or {@code null} when not applicable
     * @param outcome decision outcome such as {@code APPLIED}
     * @param actor principal or subsystem that made the decision
     * @param detail structured detail serialized as JSON
     */
    public void record(
            long orderId,
            String event,
            OrderState from,
            OrderState to,
            String outcome,
            String actor,
            Map<String, Object> detail) {
        try {
            outboxWriter.recordAccepted(
                    new AuditEvent(
                            AuditLogRepository.ORDER_AGGREGATE_TYPE,
                            Long.toString(orderId),
                            event,
                            from == null ? null : from.name(),
                            to == null ? null : to.name(),
                            outcome,
                            actor,
                            clock.instant(),
                            detail));
        } catch (RuntimeException ex) {
            recordFailure(orderId, event, outcome, ex);
        }
    }

    /**
     * Records a rejected transition in its own committed transaction.
     *
     * @param orderId order the rejection belongs to
     * @param event event that was rejected
     * @param outcome rejection reason
     * @param detail structured detail serialized as JSON
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordRejected(
            long orderId, String event, String outcome, Map<String, Object> detail) {
        AuditLogEntity row = new AuditLogEntity();
        row.setAggregateType(AuditLogRepository.ORDER_AGGREGATE_TYPE);
        row.setAggregateId(Long.toString(orderId));
        row.setEventType(event);
        row.setOutcome(outcome);

        try {
            row.setDetail(serialize(detail));
            audits.saveAndFlush(row);
        } catch (RuntimeException ex) {
            recordFailure(orderId, event, outcome, ex);
            TransactionAspectSupport.currentTransactionStatus().setRollbackOnly();
        }
    }

    private void recordFailure(long orderId, String event, String outcome, RuntimeException ex) {
        log.error(
                "Failed to persist audit row for order {} event {} outcome {}",
                orderId,
                event,
                outcome,
                ex);
        Counter.builder(FAILURE_COUNTER)
                .description("Audit rows that could not be persisted")
                .register(meterRegistry)
                .increment();
    }

    private String serialize(Map<String, Object> detail) {
        if (detail == null) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(detail);
        } catch (JsonProcessingException ex) {
            throw new IllegalArgumentException("Audit detail is not serializable", ex);
        }
    }
}
