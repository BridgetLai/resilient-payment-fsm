package com.resilientpay.payment.persistence.repository;

import com.resilientpay.payment.domain.order.OrderState;
import com.resilientpay.payment.persistence.entity.OrderEntity;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

/**
 * Read access to orders.
 *
 * <p>State-changing CAS updates are added by the native CAS task; this interface only exposes
 * derived reads for services and schedulers.
 */
public interface OrderRepository extends JpaRepository<OrderEntity, Long> {

    Optional<OrderEntity> findByOrderNo(String orderNo);

    List<OrderEntity> findByBasketId(String basketId);

    List<OrderEntity> findByStatusAndPaymentTimeoutAtLessThanEqual(
            OrderState status, Instant paymentTimeoutAt);
}
