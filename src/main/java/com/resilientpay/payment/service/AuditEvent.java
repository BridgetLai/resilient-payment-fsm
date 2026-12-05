package com.resilientpay.payment.service;

import java.time.Instant;
import java.util.Map;

/**
 * Business audit event captured by an accepted decision.
 *
 * <p>The writer turns this into the self-contained envelope stored in {@code t_audit_outbox} and
 * later materialised by {@link AuditOutboxRelay}.
 *
 * @param aggregateType order, refund, or store
 * @param aggregateId aggregate identifier
 * @param event event name from the FSM contract
 * @param fromState state before the decision, or {@code null}
 * @param toState state after the decision, or {@code null}
 * @param outcome decision outcome
 * @param actor canonical actor string, or {@code null} for system events
 * @param occurredAt business time of the decision
 * @param detail event-specific detail serialised as JSON
 */
public record AuditEvent(
        String aggregateType,
        String aggregateId,
        String event,
        String fromState,
        String toState,
        String outcome,
        String actor,
        Instant occurredAt,
        Map<String, Object> detail) {}
