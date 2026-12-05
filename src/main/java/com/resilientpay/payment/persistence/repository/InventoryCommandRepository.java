package com.resilientpay.payment.persistence.repository;

import com.resilientpay.payment.persistence.entity.InventoryCommandEntity;
import java.time.Instant;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/** Read access and native status updates for pending inventory commands. */
public interface InventoryCommandRepository extends JpaRepository<InventoryCommandEntity, Long> {

    List<InventoryCommandEntity> findByStatusAndNextRetryAtLessThanEqual(
            String status, Instant nextRetryAt);

    List<InventoryCommandEntity> findByOrderId(long orderId);

    boolean existsByIdempotencyKey(String idempotencyKey);

    /**
     * Acknowledges one pending inventory command.
     *
     * @param id command identifier
     * @param version version the row must still have
     * @return number of updated rows, {@code 1} on success and {@code 0} on a CAS conflict
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(
            value =
                    """
                    UPDATE t_inventory_command
                       SET status = 'SENT',
                           version = version + 1
                     WHERE id = :id
                       AND status = 'PENDING'
                       AND version = :version
                    """,
            nativeQuery = true)
    int markSent(@Param("id") long id, @Param("version") long version);

    /**
     * Moves a pending inventory command to the dead-letter state.
     *
     * @param id command identifier
     * @param version version the row must still have
     * @param lastError final delivery error
     * @return number of updated rows, {@code 1} on success and {@code 0} on a CAS conflict
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(
            value =
                    """
                    UPDATE t_inventory_command
                       SET status = 'DEAD_LETTER',
                           last_error = :lastError,
                           version = version + 1
                     WHERE id = :id
                       AND status = 'PENDING'
                       AND version = :version
                    """,
            nativeQuery = true)
    int markDeadLetter(
            @Param("id") long id,
            @Param("version") long version,
            @Param("lastError") String lastError);
}
