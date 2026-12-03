package com.resilientpay.payment.persistence.repository;

import com.resilientpay.payment.persistence.entity.StoreInventoryEntity;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

/** Read access to the local store inventory pool. */
public interface StoreInventoryRepository extends JpaRepository<StoreInventoryEntity, Long> {

    Optional<StoreInventoryEntity> findByStoreIdAndSku(String storeId, String sku);

    List<StoreInventoryEntity> findByStoreId(String storeId);
}
