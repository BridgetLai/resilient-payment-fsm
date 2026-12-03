package com.resilientpay.payment.persistence.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

/** Persistence representation of the local store inventory pool for one SKU. */
@Entity
@Table(name = "t_store_inventory")
public class StoreInventoryEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "store_id", nullable = false, length = 64)
    private String storeId;

    @Column(name = "sku", nullable = false, length = 64)
    private String sku;

    @Column(name = "allocated_qty", nullable = false)
    private int allocatedQty;

    @Column(name = "online_hold_qty", nullable = false)
    private int onlineHoldQty;

    @Column(name = "pos_hold_qty", nullable = false)
    private int posHoldQty;

    @Column(name = "safety_stock", nullable = false)
    private int safetyStock;

    @Version
    @Column(name = "version", nullable = false)
    private long version;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @UpdateTimestamp
    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    public StoreInventoryEntity() {}

    public Long getId() {
        return id;
    }

    public String getStoreId() {
        return storeId;
    }

    public void setStoreId(String storeId) {
        this.storeId = storeId;
    }

    public String getSku() {
        return sku;
    }

    public void setSku(String sku) {
        this.sku = sku;
    }

    public int getAllocatedQty() {
        return allocatedQty;
    }

    public void setAllocatedQty(int allocatedQty) {
        this.allocatedQty = allocatedQty;
    }

    public int getOnlineHoldQty() {
        return onlineHoldQty;
    }

    public void setOnlineHoldQty(int onlineHoldQty) {
        this.onlineHoldQty = onlineHoldQty;
    }

    public int getPosHoldQty() {
        return posHoldQty;
    }

    public void setPosHoldQty(int posHoldQty) {
        this.posHoldQty = posHoldQty;
    }

    public int getSafetyStock() {
        return safetyStock;
    }

    public void setSafetyStock(int safetyStock) {
        this.safetyStock = safetyStock;
    }

    public long getVersion() {
        return version;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }
}
