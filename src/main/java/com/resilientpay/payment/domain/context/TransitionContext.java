package com.resilientpay.payment.domain.context;

import com.resilientpay.payment.domain.order.GatewayObservation;
import com.resilientpay.payment.domain.order.OrderSnapshot;
import com.resilientpay.payment.domain.refund.RefundSnapshot;
import java.time.Instant;
import java.util.List;

/**
 * Immutable input to guard predicates and transition selection.
 *
 * <p>Every value is read before the order lock is acquired; guards are pure and never perform
 * I/O.
 *
 * @param order current order snapshot
 * @param refunds refunds considered by the transition
 * @param observation gateway observation, or {@code null} when no query was made
 * @param paidAmountMinor amount claimed by the event or observation, or {@code null}
 * @param currency currency claimed by the event or observation, or {@code null}
 * @param merchantId merchant claimed by the event or observation, or {@code null}
 * @param orderNo order number claimed by the event or observation, or {@code null}
 * @param channelTxId channel transaction identifier claimed by the event or observation
 * @param amountMatch whether amount, currency, merchant, and order identifiers all match
 * @param timeoutElapsed whether the payment deadline has passed
 * @param managerOverrideValid whether a valid manager override accompanies the event
 * @param approvalValid whether the required risk or operations approval is recorded
 * @param retryCount current retry count
 * @param maxRetryCount retry limit
 * @param now current UTC time
 */
public record TransitionContext(
        OrderSnapshot order,
        List<RefundSnapshot> refunds,
        GatewayObservation observation,
        Long paidAmountMinor,
        String currency,
        String merchantId,
        String orderNo,
        String channelTxId,
        boolean amountMatch,
        boolean timeoutElapsed,
        boolean managerOverrideValid,
        boolean approvalValid,
        int retryCount,
        int maxRetryCount,
        Instant now) {

    public TransitionContext {
        refunds = List.copyOf(refunds);
    }
}
