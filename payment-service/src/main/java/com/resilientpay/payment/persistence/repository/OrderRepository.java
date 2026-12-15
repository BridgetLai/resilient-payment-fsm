package com.resilientpay.payment.persistence.repository;

import com.resilientpay.payment.domain.order.OrderState;
import com.resilientpay.payment.persistence.entity.OrderEntity;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/** Read access and native compare-and-swap status updates for orders. */
public interface OrderRepository extends JpaRepository<OrderEntity, Long> {

    Optional<OrderEntity> findByOrderNo(String orderNo);

    List<OrderEntity> findByBasketId(String basketId);

    List<OrderEntity> findByMerchantIdAndStoreIdAndBasketId(
            String merchantId, String storeId, String basketId);

    /**
     * Finds baskets that have more than one paid order.
     *
     * <p>One physical basket expects one successful payment. More than one {@code PAID} order with
     * the same basket id is a cross-order duplicate charge and must be reconciled.
     *
     * @return basket identifiers with more than one paid order
     */
    @Query(
            value =
                    """
                    SELECT merchant_id, store_id, basket_id
                      FROM t_order
                     WHERE status = 'PAID'
                       AND basket_id IS NOT NULL
                     GROUP BY merchant_id, store_id, basket_id
                    HAVING COUNT(*) > 1
                    """,
            nativeQuery = true)
    List<Object[]> findBasketsWithMultiplePaidOrders();

    List<OrderEntity> findByStatusAndPaymentTimeoutAtLessThanEqual(
            OrderState status, Instant paymentTimeoutAt);

    /**
     * Applies an order state transition only if the row still has the expected status and version.
     *
     * <p>A zero-row result is a CAS conflict; the caller re-reads the order and lets the FSM
     * decide again. Nullable payment fields are written only when provided, so a transition that
     * does not touch payment preserves the submitted channel transaction id and paid amount.
     *
     * @param id order identifier
     * @param expected status the order must still have
     * @param version version the order must still have
     * @param target new status
     * @param needReconcile new reconciliation flag
     * @param gatewayClosed new gateway-closed flag
     * @param paidAmountMinor captured amount in minor units, or {@code null} to keep the current
     *     value
     * @param channelTxId gateway channel transaction identifier, or {@code null} to keep the
     *     current value
     * @return number of updated rows, {@code 1} on success and {@code 0} on a CAS conflict
     */
    default int casStatus(
            long id,
            OrderState expected,
            long version,
            OrderState target,
            boolean needReconcile,
            boolean gatewayClosed,
            Long paidAmountMinor,
            String channelTxId) {
        return casStatusNative(
                id,
                expected.name(),
                version,
                target.name(),
                needReconcile,
                gatewayClosed,
                paidAmountMinor,
                channelTxId);
    }

    /**
     * Records the gateway channel transaction id only while the order is still {@code PAYING} and
     * has none.
     *
     * <p>Order submission is idempotent at the gateway, so concurrent duplicate creates may each
     * obtain the same code. This conditional write makes the first writer win without an
     * optimistic-lock failure; the loser re-reads the committed value. The status predicate stops a
     * cancel or force close that committed during the gateway call from receiving a payment code.
     *
     * @param id order identifier
     * @param channelTxId gateway channel transaction id to record
     * @return number of updated rows, {@code 1} on the first write and {@code 0} afterwards
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(
            value =
                    """
                    UPDATE t_order
                       SET channel_tx_id = :channelTxId,
                           version = version + 1
                     WHERE id = :id
                       AND status = 'PAYING'
                       AND channel_tx_id IS NULL
                    """,
            nativeQuery = true)
    int casChannelTxId(
            @Param("id") long id, @Param("channelTxId") String channelTxId);

    /**
     * Clears the reconciliation flag after a gateway-confirmed closed and unpaid observation.
     *
     * <p>Rule 16e only clears the flag for a {@code CLOSED} observation; an {@code UNPAID} result
     * means the gateway order is still open and reconciliation must continue.
     *
     * @param id order identifier
     * @return number of updated rows, {@code 1} when the flag changed and {@code 0} otherwise
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(
            value =
                    """
                    UPDATE t_order
                       SET need_reconcile = FALSE,
                           version = version + 1
                     WHERE id = :id
                       AND need_reconcile = TRUE
                    """,
            nativeQuery = true)
    int clearNeedReconcile(@Param("id") long id);

    /**
     * Sets the reconciliation flag after an outbox task exhausts or fails definitively.
     *
     * @param id order identifier
     * @return number of updated rows, {@code 1} when the flag changed and {@code 0} otherwise
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(
            value =
                    """
                    UPDATE t_order
                       SET need_reconcile = TRUE,
                           version = version + 1
                     WHERE id = :id
                       AND need_reconcile = FALSE
                    """,
            nativeQuery = true)
    int setNeedReconcile(@Param("id") long id);

    /**
     * Records that the gateway transaction is confirmed closed.
     *
     * @param id order identifier
     * @return number of updated rows, {@code 1} when the flag changed and {@code 0} otherwise
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(
            value =
                    """
                    UPDATE t_order
                       SET gateway_closed = TRUE,
                           version = version + 1
                     WHERE id = :id
                       AND gateway_closed = FALSE
                    """,
            nativeQuery = true)
    int markGatewayClosed(@Param("id") long id);

    /**
     * String-typed form of {@link #casStatus} used by the native query so that enum values bind as
     * their JPA {@link jakarta.persistence.EnumType#STRING} names.
     *
     * @param id order identifier
     * @param expected expected status name
     * @param version expected version
     * @param target target status name
     * @param needReconcile new reconciliation flag
     * @param gatewayClosed new gateway-closed flag
     * @param paidAmountMinor captured amount, or {@code null} to keep the current value
     * @param channelTxId channel transaction identifier, or {@code null} to keep the current value
     * @return number of updated rows
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(
            value =
                    """
                    UPDATE t_order
                       SET status = :target,
                           need_reconcile = :needReconcile,
                           gateway_closed = :gatewayClosed,
                           paid_amount_minor = COALESCE(:paidAmountMinor, paid_amount_minor),
                           channel_tx_id = COALESCE(:channelTxId, channel_tx_id),
                           version = version + 1
                     WHERE id = :id
                       AND status = :expected
                       AND version = :version
                    """,
            nativeQuery = true)
    int casStatusNative(
            @Param("id") long id,
            @Param("expected") String expected,
            @Param("version") long version,
            @Param("target") String target,
            @Param("needReconcile") boolean needReconcile,
            @Param("gatewayClosed") boolean gatewayClosed,
            @Param("paidAmountMinor") Long paidAmountMinor,
            @Param("channelTxId") String channelTxId);
}
