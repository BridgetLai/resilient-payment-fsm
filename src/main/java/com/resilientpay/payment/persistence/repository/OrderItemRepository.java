package com.resilientpay.payment.persistence.repository;

import com.resilientpay.payment.persistence.entity.OrderItemEntity;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

/** Read access to the line items of an order. */
public interface OrderItemRepository extends JpaRepository<OrderItemEntity, Long> {

    List<OrderItemEntity> findByOrderId(long orderId);
}
