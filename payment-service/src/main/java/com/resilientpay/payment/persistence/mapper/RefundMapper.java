package com.resilientpay.payment.persistence.mapper;

import com.resilientpay.payment.domain.refund.RefundSnapshot;
import com.resilientpay.payment.persistence.entity.RefundOrderEntity;
import org.springframework.stereotype.Component;

/** Converts a persistence refund row into the framework-free domain snapshot. */
@Component
public class RefundMapper {

    /**
     * Maps a refund entity to a domain snapshot.
     *
     * @param entity persistence refund
     * @return immutable domain snapshot
     */
    public RefundSnapshot toSnapshot(RefundOrderEntity entity) {
        long orderId = entity.getOrder() == null || entity.getOrder().getId() == null
                ? 0L
                : entity.getOrder().getId();
        Long itemId = entity.getItem() == null || entity.getItem().getId() == null
                ? null
                : entity.getItem().getId();
        return new RefundSnapshot(
                entity.getId() == null ? 0L : entity.getId(),
                entity.getRefundId(),
                orderId,
                itemId,
                entity.getAmountMinor(),
                entity.getRefundedQty(),
                entity.getStatus(),
                entity.getFailureCode(),
                entity.getVersion());
    }
}
