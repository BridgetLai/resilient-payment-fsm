package com.resilientpay.payment.persistence.repository;

import com.resilientpay.payment.persistence.entity.InventoryReservationEntity;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/** Read access and native status updates for POS inventory reservations. */
public interface InventoryReservationRepository
        extends JpaRepository<InventoryReservationEntity, Long> {

    List<InventoryReservationEntity> findByOrderId(long orderId);

    List<InventoryReservationEntity> findByOrderIdAndStatus(long orderId, String status);

    List<InventoryReservationEntity> findByOrderStoreIdAndStatus(String storeId, String status);

    boolean existsByOrderIdAndStatus(long orderId, String status);

    List<InventoryReservationEntity> findByStatus(String status);

    /**
     * Claims a reservation for a status change only if it is still in the expected status.
     *
     * <p>The compare-and-swap makes {@code consume} and {@code release} safe to retry: a duplicate
     * caller sees zero updated rows and skips the store-pool write. The caller updates the store
     * pool only after claiming the row, so a failed pool update rolls the claim back.
     *
     * @param orderId order identifier
     * @param itemId order item identifier
     * @param expected status the row must still have
     * @param target new status
     * @return number of updated rows, {@code 1} on success and {@code 0} when already transitioned
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(
            value =
                    """
                    UPDATE t_inventory_reservation
                       SET status = :target,
                           version = version + 1
                     WHERE order_id = :orderId
                       AND item_id = :itemId
                       AND status = :expected
                    """,
            nativeQuery = true)
    int casStatus(
            @Param("orderId") long orderId,
            @Param("itemId") long itemId,
            @Param("expected") String expected,
            @Param("target") String target);
}
