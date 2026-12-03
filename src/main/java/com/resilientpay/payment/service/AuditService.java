package com.resilientpay.payment.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.resilientpay.payment.domain.order.OrderState;
import com.resilientpay.payment.persistence.entity.AuditLogEntity;
import com.resilientpay.payment.persistence.repository.AuditLogRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.interceptor.TransactionAspectSupport;

/**
 * Writes durable audit rows for order decisions.
 *
 * <p>Rejected transitions and guard failures must leave a trace even when the surrounding business
 * transaction rolls back. Both record methods therefore run in a {@code REQUIRES_NEW} transaction.
 * Audit is best-effort: a failure to serialize or persist the detail is logged and counted, and the
 * new transaction is marked rollback-only, so the business path never sees an audit exception.
 */
@Service
public class AuditService {

    private static final Logger log = LoggerFactory.getLogger(AuditService.class);

    private static final String FAILURE_COUNTER = "payment.audit.failures";

    private final AuditLogRepository audits;
    private final ObjectMapper objectMapper;
    private final MeterRegistry meterRegistry;

    public AuditService(
            AuditLogRepository audits, ObjectMapper objectMapper, MeterRegistry meterRegistry) {
        this.audits = audits;
        this.objectMapper = objectMapper;
        this.meterRegistry = meterRegistry;
    }

    /**
     * Records a transition decision in its own committed transaction.
     *
     * @param orderId order the decision belongs to
     * @param event event name from the FSM contract
     * @param from state before the decision, or {@code null} when not applicable
     * @param to state after the decision, or {@code null} when not applicable
     * @param outcome decision outcome such as {@code APPLIED} or {@code INVALID_TRANSITION}
     * @param actor principal or subsystem that made the decision
     * @param detail structured detail serialized as JSON
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void record(
            long orderId,
            String event,
            OrderState from,
            OrderState to,
            String outcome,
            String actor,
            Map<String, Object> detail) {
        AuditLogEntity row = new AuditLogEntity();
        row.setAggregateType(AuditLogRepository.ORDER_AGGREGATE_TYPE);
        row.setAggregateId(Long.toString(orderId));
        row.setEventType(event);
        row.setFromState(from == null ? null : from.name());
        row.setToState(to == null ? null : to.name());
        row.setOutcome(outcome);
        row.setActor(actor);

        try {
            row.setDetail(serialize(detail));
            audits.saveAndFlush(row);
        } catch (RuntimeException ex) {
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
            TransactionAspectSupport.currentTransactionStatus().setRollbackOnly();
        }
    }

    /**
     * Records a rejected transition, which has no before/after state.
     *
     * @param orderId order the rejection belongs to
     * @param event event that was rejected
     * @param outcome rejection reason
     * @param detail structured detail serialized as JSON
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordRejected(
            long orderId, String event, String outcome, Map<String, Object> detail) {
        record(orderId, event, null, null, outcome, null, detail);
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
