package com.resilientpay.payment.persistence.repository;

import com.resilientpay.payment.persistence.entity.InventoryReservationEntity;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

/** Read access to POS inventory reservations. */
public interface InventoryReservationRepository
        extends JpaRepository<InventoryReservationEntity, Long> {

    List<InventoryReservationEntity> findByOrderId(long orderId);

    List<InventoryReservationEntity> findByOrderIdAndStatus(long orderId, String status);

    boolean existsByOrderIdAndStatus(long orderId, String status);

    List<InventoryReservationEntity> findByStatus(String status);
}
