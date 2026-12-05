package com.resilientpay.payment.service;

import java.time.Instant;

/**
 * One validated audit record, ready to be inserted into {@code t_audit_log}.
 *
 * @param eventId idempotency key from the audit envelope
 * @param aggregateType order, refund, or store
 * @param aggregateId aggregate identifier
 * @param event event name from the FSM contract
 * @param fromState state before the decision, or {@code null}
 * @param toState state after the decision, or {@code null}
 * @param outcome decision outcome
 * @param actor canonical actor string
 * @param occurredAt business time of the decision
 * @param detail event envelope serialised as JSON
 */
public record AuditRecord(
        String eventId,
        String aggregateType,
        String aggregateId,
        String event,
        String fromState,
        String toState,
        String outcome,
        String actor,
        Instant occurredAt,
        String detail) {}
