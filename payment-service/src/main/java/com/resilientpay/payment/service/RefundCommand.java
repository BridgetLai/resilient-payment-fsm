package com.resilientpay.payment.service;

import com.resilientpay.payment.domain.context.ManualResolutionOutcome;
import com.resilientpay.payment.domain.context.RefundEventPayload;

/**
 * Refund-specific input attached to a pipeline trigger.
 *
 * <p>Only one of the three shapes is populated per trigger: an item-refund request, a verified
 * refund callback, or an operator manual-resolution outcome. The nullable fields mirror the
 * refund fields on {@code TransitionContext} so the pipeline can build one context for every FSM
 * row.
 *
 * @param callback verified refund callback, or {@code null}
 * @param qty requested item-refund quantity, or {@code null}
 * @param itemId requested item-refund target item, or {@code null}
 * @param amountMinor requested item-refund amount, or {@code null}
 * @param refundId refund identifier generated for an item refund, or {@code null}
 * @param resolution operator manual-resolution outcome, or {@code null}
 */
record RefundCommand(
        RefundEventPayload callback,
        Integer qty,
        Long itemId,
        Long amountMinor,
        String refundId,
        ManualResolutionOutcome resolution) {

    static RefundCommand forItemRefund(long itemId, int qty, long amountMinor, String refundId) {
        return new RefundCommand(null, qty, itemId, amountMinor, refundId, null);
    }

    static RefundCommand forCallback(RefundEventPayload callback) {
        return new RefundCommand(callback, null, null, null, null, null);
    }

    static RefundCommand forManualResolution(ManualResolutionOutcome resolution) {
        return new RefundCommand(null, null, null, null, null, resolution);
    }

    String effectiveRefundId() {
        return callback != null ? callback.refundId() : refundId;
    }

    Long effectiveAmountMinor() {
        if (callback != null && callback.settledAmount() != null) {
            return callback.settledAmount().amountMinor();
        }
        return amountMinor;
    }

    String failureCode() {
        return callback != null ? callback.failureCode() : null;
    }
}
