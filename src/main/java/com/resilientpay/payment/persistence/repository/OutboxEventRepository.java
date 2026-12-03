package com.resilientpay.payment.persistence.repository;

import com.resilientpay.payment.persistence.entity.OutboxEventEntity;
import java.time.Instant;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

/** Read access to pending outbox tasks. */
public interface OutboxEventRepository extends JpaRepository<OutboxEventEntity, Long> {

    List<OutboxEventEntity> findByStatusAndNextRetryAtLessThanEqual(
            String status, Instant nextRetryAt);

    List<OutboxEventEntity> findByAggregateTypeAndAggregateId(
            String aggregateType, String aggregateId);
}
