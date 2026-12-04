package com.resilientpay.payment.persistence.repository;

import com.resilientpay.payment.persistence.entity.OutboxEventEntity;
import java.time.Instant;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/** Read access and native compare-and-swap status updates for pending outbox tasks. */
public interface OutboxEventRepository extends JpaRepository<OutboxEventEntity, Long> {

    List<OutboxEventEntity> findByStatusAndNextRetryAtLessThanEqual(
            String status, Instant nextRetryAt);

    List<OutboxEventEntity> findByAggregateTypeAndAggregateId(
            String aggregateType, String aggregateId);

    /**
     * Marks a pending outbox row as sent only if its version still matches.
     *
     * <p>A zero-row result is a CAS conflict or a row that is no longer pending; either way the
     * caller must not treat the task as delivered.
     *
     * @param id outbox event identifier
     * @param version version the row must still have
     * @return number of updated rows, {@code 1} on success and {@code 0} on a CAS conflict
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(
            value =
                    """
                    UPDATE t_gateway_outbox
                       SET status = 'SENT',
                           version = version + 1
                     WHERE id = :id
                       AND status = 'PENDING'
                       AND version = :version
                    """,
            nativeQuery = true)
    int markSent(@Param("id") long id, @Param("version") long version);
}
