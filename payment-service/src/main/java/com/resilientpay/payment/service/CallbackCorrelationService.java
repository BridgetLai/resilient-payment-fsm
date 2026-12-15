package com.resilientpay.payment.service;

import com.resilientpay.payment.persistence.entity.OrderEntity;
import com.resilientpay.payment.persistence.repository.OrderRepository;
import java.util.Objects;
import org.springframework.stereotype.Service;

/**
 * Correlates a payment callback with the local order it claims to settle.
 *
 * <p>The gateway transaction was recorded synchronously at submission, so a callback must agree on
 * merchant, order number, and channel transaction id. A mismatched pair is an invariant violation:
 * callers must store and alert it but never apply it to the order. When the order has no stored
 * channel transaction id yet, the callback establishes it and the merchant/order match is enough.
 */
@Service
public class CallbackCorrelationService {

    private final OrderRepository orders;

    public CallbackCorrelationService(OrderRepository orders) {
        this.orders = Objects.requireNonNull(orders, "orders");
    }

    /**
     * Classifies the callback against the stored order.
     *
     * @param orderNo merchant order number from the callback
     * @param channelTxId gateway channel transaction id from the callback
     * @param merchantId merchant identifier from the callback
     * @return correlation result
     */
    public CorrelationResult correlate(
            String orderNo, String channelTxId, String merchantId) {
        if (orderNo == null || orderNo.isBlank()) {
            return CorrelationResult.UNKNOWN_ORDER;
        }
        OrderEntity order = orders.findByOrderNo(orderNo).orElse(null);
        if (order == null) {
            return CorrelationResult.UNKNOWN_ORDER;
        }
        if (channelTxId == null || !Objects.equals(merchantId, order.getChannelMerchantId())) {
            return CorrelationResult.MISMATCH;
        }
        if (order.getChannelTxId() != null && !order.getChannelTxId().equals(channelTxId)) {
            return CorrelationResult.MISMATCH;
        }
        return CorrelationResult.MATCHED;
    }

    /** Outcome of matching a callback to a local order. */
    public enum CorrelationResult {
        /** The callback agrees with every identifier stored for the order. */
        MATCHED,
        /** The order exists but the merchant or channel transaction id disagrees. */
        MISMATCH,
        /** No local order has the callback's order number. */
        UNKNOWN_ORDER
    }
}
