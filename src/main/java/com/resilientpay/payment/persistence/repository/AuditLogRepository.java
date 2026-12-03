package com.resilientpay.payment.persistence.repository;

import com.resilientpay.payment.persistence.entity.AuditLogEntity;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

/**
 * Read access to the audit trail.
 *
 * <p>Audit rows store the aggregate as a type/value pair. The order-shaped helpers keep callers
 * from depending on the aggregate column layout.
 */
public interface AuditLogRepository extends JpaRepository<AuditLogEntity, Long> {

    String ORDER_AGGREGATE_TYPE = "ORDER";

    List<AuditLogEntity> findByAggregateTypeAndAggregateIdOrderByIdAsc(
            String aggregateType, String aggregateId);

    long countByAggregateTypeAndAggregateIdAndEventType(
            String aggregateType, String aggregateId, String eventType);

    default List<AuditLogEntity> findByOrderId(long orderId) {
        return findByAggregateTypeAndAggregateIdOrderByIdAsc(
                ORDER_AGGREGATE_TYPE, Long.toString(orderId));
    }

    default long countByOrderAndEvent(long orderId, String event) {
        return countByAggregateTypeAndAggregateIdAndEventType(
                ORDER_AGGREGATE_TYPE, Long.toString(orderId), event);
    }
}
