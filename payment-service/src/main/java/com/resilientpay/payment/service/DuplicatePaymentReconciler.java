package com.resilientpay.payment.service;

import com.resilientpay.payment.persistence.repository.OrderRepository;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import org.springframework.stereotype.Service;

/**
 * Detects cross-order duplicate payments by basket.
 *
 * <p>One physical basket expects one successful payment. A new order after a failure reuses the
 * basket id, so two {@code PAID} orders for the same basket mean the customer was charged twice.
 * This T+1 backstop raises one P1 alert per affected basket; the automated settlement report owns
 * the refund.
 */
@Service
public class DuplicatePaymentReconciler {

    /** Alert code raised once per basket with more than one paid order. */
    public static final String DUPLICATE_PAYMENT_BASKET = "DUPLICATE_PAYMENT_BASKET";

    private final OrderRepository orders;
    private final AlertSink alerts;

    public DuplicatePaymentReconciler(OrderRepository orders, AlertSink alerts) {
        this.orders = Objects.requireNonNull(orders, "orders");
        this.alerts = Objects.requireNonNull(alerts, "alerts");
    }

    /** Raises one alert for every basket with more than one paid order. */
    public void scan() {
        for (Object[] row : orders.findBasketsWithMultiplePaidOrders()) {
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("merchantId", row[0]);
            detail.put("storeId", row[1]);
            detail.put("basketId", row[2]);
            alerts.raise(DUPLICATE_PAYMENT_BASKET, detail);
        }
    }
}
