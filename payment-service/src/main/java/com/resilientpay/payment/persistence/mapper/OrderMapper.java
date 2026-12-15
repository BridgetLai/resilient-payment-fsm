package com.resilientpay.payment.persistence.mapper;

import com.resilientpay.payment.domain.order.OrderItemSnapshot;
import com.resilientpay.payment.domain.order.OrderSnapshot;
import com.resilientpay.payment.domain.refund.RefundSnapshot;
import com.resilientpay.payment.persistence.entity.OrderEntity;
import com.resilientpay.payment.persistence.entity.OrderItemEntity;
import java.util.List;
import org.springframework.stereotype.Component;

/**
 * Converts a persistence order graph into the framework-free domain snapshot used by the FSM.
 *
 * <p>Relationships are assumed to be loaded by the caller inside a transaction; the mapper never
 * triggers business logic or database access itself.
 */
@Component
public class OrderMapper {

    private final RefundMapper refundMapper;

    public OrderMapper(RefundMapper refundMapper) {
        this.refundMapper = refundMapper;
    }

    /**
     * Maps an order entity, including its items and refunds, to a domain snapshot.
     *
     * @param entity persistence order
     * @return immutable domain snapshot
     */
    public OrderSnapshot toSnapshot(OrderEntity entity) {
        List<OrderItemSnapshot> items =
                entity.getItems().stream().map(OrderMapper::toItemSnapshot).toList();
        List<RefundSnapshot> refunds =
                entity.getRefunds().stream().map(refundMapper::toSnapshot).toList();
        return new OrderSnapshot(
                entity.getId() == null ? 0L : entity.getId(),
                entity.getOrderNo(),
                entity.getMerchantId(),
                entity.getChannel(),
                entity.getStoreId(),
                entity.getTerminalId(),
                entity.getBasketId(),
                entity.getCurrency(),
                entity.getOrderAmountMinor(),
                entity.getPaidAmountMinor(),
                entity.getChannelTxId(),
                entity.getStatus(),
                entity.getVersion(),
                entity.isNeedReconcile(),
                entity.isGatewayClosed(),
                entity.getPaymentTimeoutAt(),
                entity.getPayFailedAt(),
                items,
                refunds,
                entity.getChannelMerchantId(),
                entity.getTerminalType(),
                entity.getOrderLineMode(),
                entity.getDescription());
    }

    private static OrderItemSnapshot toItemSnapshot(OrderItemEntity item) {
        return new OrderItemSnapshot(
                item.getId() == null ? 0L : item.getId(),
                item.getSku(),
                item.getQty(),
                item.getUnitPriceMinor(),
                item.getRefundableQty(),
                item.getRefundableAmountMinor(),
                item.getVersion());
    }
}
