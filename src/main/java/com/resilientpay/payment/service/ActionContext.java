package com.resilientpay.payment.service;

import com.resilientpay.payment.domain.order.OrderEvent;
import com.resilientpay.payment.domain.order.OrderSnapshot;
import com.resilientpay.payment.fsm.TransitionDecision;
import java.util.Map;

/**
 * Immutable data passed to one business action handler.
 *
 * @param order order snapshot at decision time
 * @param event event that produced the decision
 * @param orderNo merchant order number
 * @param actor principal or subsystem that triggered the event, or {@code null}
 * @param reason operator reason, or {@code null}
 * @param decision winning FSM decision
 * @param paidAmountMinor claimed paid amount, or {@code null}
 * @param currency claimed currency, or {@code null}
 * @param merchantId claimed merchant id, or {@code null}
 * @param channelTxId claimed channel transaction id, or {@code null}
 * @param refund refund-specific command, or {@code null}
 * @param detail mutable audit detail accumulated by the action handlers
 */
record ActionContext(
        OrderSnapshot order,
        OrderEvent event,
        String orderNo,
        String actor,
        String reason,
        TransitionDecision decision,
        Long paidAmountMinor,
        String currency,
        String merchantId,
        String channelTxId,
        RefundCommand refund,
        Map<String, Object> detail) {}
