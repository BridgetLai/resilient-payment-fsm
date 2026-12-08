package com.resilientpay.payment.persistence.repository;

import com.resilientpay.payment.persistence.entity.OrderItemEntity;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/** Read access and native compare-and-swap refund deductions for order items. */
public interface OrderItemRepository extends JpaRepository<OrderItemEntity, Long> {

    List<OrderItemEntity> findByOrderId(long orderId);

    /**
     * Deducts refunded quantity and amount only if both remaining balances and the version still
     * allow it.
     *
     * <p>A zero-row result is a CAS conflict or an over-refund attempt; the caller maps it to a
     * retryable conflict. The version predicate prevents two concurrent refunds from deducting
     * the same balance.
     *
     * @param id order item identifier
     * @param qty quantity to deduct
     * @param amountMinor amount in minor currency units to deduct
     * @param version version the item must still have
     * @return number of updated rows, {@code 1} on success and {@code 0} on a CAS conflict
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(
            value =
                    """
                    UPDATE t_order_item
                       SET refundable_qty = refundable_qty - :qty,
                           refundable_amount_minor = refundable_amount_minor - :amountMinor,
                           version = version + 1
                     WHERE id = :id
                       AND refundable_qty >= :qty
                       AND refundable_amount_minor >= :amountMinor
                       AND version = :version
                    """,
            nativeQuery = true)
    int casRefund(
            @Param("id") long id,
            @Param("qty") int qty,
            @Param("amountMinor") long amountMinor,
            @Param("version") long version);
}
