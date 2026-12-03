package com.resilientpay.payment.persistence.repository;

import com.resilientpay.payment.domain.refund.RefundStatus;
import com.resilientpay.payment.persistence.entity.RefundOrderEntity;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

/** Read access to refunds. */
public interface RefundOrderRepository extends JpaRepository<RefundOrderEntity, Long> {

    Optional<RefundOrderEntity> findByRefundId(String refundId);

    List<RefundOrderEntity> findByOrderId(long orderId);

    List<RefundOrderEntity> findByOrderIdAndStatus(long orderId, RefundStatus status);
}
