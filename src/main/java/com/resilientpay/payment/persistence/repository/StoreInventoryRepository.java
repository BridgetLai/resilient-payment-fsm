package com.resilientpay.payment.persistence.repository;

import com.resilientpay.payment.persistence.entity.StoreInventoryEntity;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/** Read access and native compare-and-swap updates for the local store inventory pool. */
public interface StoreInventoryRepository extends JpaRepository<StoreInventoryEntity, Long> {

    Optional<StoreInventoryEntity> findByStoreIdAndSku(String storeId, String sku);

    List<StoreInventoryEntity> findByStoreId(String storeId);

    /**
     * Takes a POS hold only if the unreserved allocation can cover it.
     *
     * <p>Availability is {@code allocated_qty - online_hold_qty - pos_hold_qty}, so units promised
     * to online orders are never held twice. A zero-row result means the requested quantity is not
     * available; the caller decides between rejecting the sale and applying the
     * {@code PHYSICAL_PRIORITY} override.
     *
     * @param storeId store identifier
     * @param sku stock keeping unit
     * @param qty quantity to hold
     * @return number of updated rows, {@code 1} on success and {@code 0} when unavailable
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(
            value =
                    """
                    UPDATE t_store_inventory
                       SET pos_hold_qty = pos_hold_qty + :qty,
                           version = version + 1
                     WHERE store_id = :storeId
                       AND sku = :sku
                       AND allocated_qty - online_hold_qty - pos_hold_qty >= :qty
                    """,
            nativeQuery = true)
    int casReserve(
            @Param("storeId") String storeId, @Param("sku") String sku, @Param("qty") int qty);

    /**
     * Takes a POS hold under {@code PHYSICAL_PRIORITY} without the online-availability predicate.
     *
     * <p>The predicate only keeps the hold inside the physical store allocation
     * ({@code allocated_qty - pos_hold_qty}); it deliberately ignores {@code online_hold_qty} so a
     * customer holding the goods can still pay. Callers must record the online shortfall this
     * creates. A zero-row result means another POS hold already exhausted the physical allocation.
     *
     * @param storeId store identifier
     * @param sku stock keeping unit
     * @param qty quantity to hold
     * @return number of updated rows, {@code 1} on success and {@code 0} when unavailable
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(
            value =
                    """
                    UPDATE t_store_inventory
                       SET pos_hold_qty = pos_hold_qty + :qty,
                           version = version + 1
                     WHERE store_id = :storeId
                       AND sku = :sku
                       AND allocated_qty - pos_hold_qty >= :qty
                    """,
            nativeQuery = true)
    int casReservePhysicalPriority(
            @Param("storeId") String storeId, @Param("sku") String sku, @Param("qty") int qty);

    /**
     * Converts a POS hold into a completed sale ({@code consume}) or gives it back
     * ({@code release}).
     *
     * <p>Consuming also reduces the store allocation because the goods left the store; releasing
     * only drops the hold. Both paths require the current POS hold to cover the quantity.
     *
     * @param storeId store identifier
     * @param sku stock keeping unit
     * @param qty quantity to consume or release
     * @param consume {@code true} to consume the sale, {@code false} to release the hold
     * @return number of updated rows, {@code 1} on success and {@code 0} on a CAS conflict
     */
    default int casConsumeOrRelease(String storeId, String sku, int qty, boolean consume) {
        return consume ? casConsume(storeId, sku, qty) : casRelease(storeId, sku, qty);
    }

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(
            value =
                    """
                    UPDATE t_store_inventory
                       SET allocated_qty = allocated_qty - :qty,
                           pos_hold_qty = pos_hold_qty - :qty,
                           version = version + 1
                     WHERE store_id = :storeId
                       AND sku = :sku
                       AND pos_hold_qty >= :qty
                       AND allocated_qty >= :qty
                    """,
            nativeQuery = true)
    int casConsume(
            @Param("storeId") String storeId, @Param("sku") String sku, @Param("qty") int qty);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(
            value =
                    """
                    UPDATE t_store_inventory
                       SET pos_hold_qty = pos_hold_qty - :qty,
                           version = version + 1
                     WHERE store_id = :storeId
                       AND sku = :sku
                       AND pos_hold_qty >= :qty
                    """,
            nativeQuery = true)
    int casRelease(
            @Param("storeId") String storeId, @Param("sku") String sku, @Param("qty") int qty);
}
