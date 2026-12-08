package com.resilientpay.payment.service;

import com.resilientpay.payment.domain.order.OrderEvent;
import com.resilientpay.payment.persistence.repository.OrderRepository;
import java.util.Objects;
import org.springframework.stereotype.Service;

/**
 * Expires a stale order through the normal pipeline.
 *
 * <p>The pipeline fetches the gateway observation before taking the order lock. The FSM applies the
 * full rule 6 matrix: confirmed unpaid expires, a paid result settles or freezes for mismatch, and
 * an unreachable gateway expires with {@code need_reconcile} plus a status check.
 */
@Service
public class ExpiryService {

    private final PaymentPipeline pipeline;
    private final OrderRepository orders;

    public ExpiryService(PaymentPipeline pipeline, OrderRepository orders) {
        this.pipeline = Objects.requireNonNull(pipeline, "pipeline");
        this.orders = Objects.requireNonNull(orders, "orders");
    }

    /**
     * Expires the order if its payment timeout elapsed and the gateway observation allows it.
     *
     * @param orderNo merchant order number
     * @return resulting order state and FSM decision
     * @throws OrderNotFoundException when the order does not exist
     */
    public TransitionResult expire(String orderNo) {
        orders.findByOrderNo(orderNo).orElseThrow(() -> new OrderNotFoundException(orderNo));
        return pipeline.handle(
                new TriggerCommand(
                        OrderEvent.EXPIRE, orderNo, null, null, false, false, "scheduler"));
    }
}
