package com.resilientpay.payment.persistence.repository;

import com.resilientpay.payment.persistence.entity.InventoryCommandEntity;
import java.time.Instant;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

/** Read access to pending inventory commands. */
public interface InventoryCommandRepository extends JpaRepository<InventoryCommandEntity, Long> {

    List<InventoryCommandEntity> findByStatusAndNextRetryAtLessThanEqual(
            String status, Instant nextRetryAt);

    List<InventoryCommandEntity> findByOrderId(long orderId);

    boolean existsByIdempotencyKey(String idempotencyKey);
}
