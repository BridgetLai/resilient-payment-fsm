package com.resilientpay.payment.outbox;

import com.resilientpay.payment.domain.order.OrderState;
import com.resilientpay.payment.persistence.entity.OrderEntity;
import com.resilientpay.payment.persistence.repository.OrderRepository;
import com.resilientpay.payment.service.ExpiryService;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Expires stale {@code PAYING} orders through the normal pipeline.
 *
 * <p>This is the recovery path for a lost callback or a dead POS terminal. A gateway-confirmed
 * unpaid order expires cleanly; an unreachable gateway expires with reconciliation set, so a T+1
 * report can settle the truth. {@code PAY_FAILED} is final in this gateway profile and is not
 * scanned.
 */
@Component
public class StalePaymentScanner {

    private static final Logger log = LoggerFactory.getLogger(StalePaymentScanner.class);
    private static final OrderState STALE_STATE = OrderState.PAYING;

    private final OrderRepository orders;
    private final ExpiryService expiry;
    private final Clock clock;

    public StalePaymentScanner(
            OrderRepository orders, ExpiryService expiry, Clock clock) {
        this.orders = Objects.requireNonNull(orders, "orders");
        this.expiry = Objects.requireNonNull(expiry, "expiry");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /** Expires every {@code PAYING} order whose payment timeout has elapsed. */
    public void scan() {
        Instant now = clock.instant();
        for (OrderEntity order :
                orders.findByStatusAndPaymentTimeoutAtLessThanEqual(STALE_STATE, now)) {
            try {
                expiry.expire(order.getOrderNo());
            } catch (RuntimeException ex) {
                // One contended or malformed order must not stop the rest of the sweep.
                log.warn("Could not expire stale order {}", order.getOrderNo(), ex);
            }
        }
    }
}
