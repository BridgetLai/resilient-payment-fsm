package com.resilientpay.payment.outbox;

import com.resilientpay.payment.persistence.entity.OutboxEventEntity;

/** Narrow delivery seam used by the after-commit channel. */
public interface OutboxTaskDeliverer {

    /**
     * Attempts one delivery without changing the retry schedule on failure.
     *
     * @param row outbox row to deliver
     * @return delivery outcome
     */
    OutboxDeliveryOutcome deliverOnce(OutboxEventEntity row);
}
