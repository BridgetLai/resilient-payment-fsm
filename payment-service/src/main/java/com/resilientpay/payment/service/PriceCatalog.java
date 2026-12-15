package com.resilientpay.payment.service;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Resolves unit prices for order items.
 *
 * <p>The reference implementation keeps the catalog in configuration: {@code catalog.prices}
 * maps a SKU (or {@code storeId:sku}) to a unit price in minor units. Unknown SKUs fall back to
 * {@code catalog.default-unit-price-minor}, which keeps demos and tests deterministic without a
 * central catalog service. Prices are server-side facts and are never accepted from a client.
 */
@Component
@ConfigurationProperties(prefix = "catalog")
public class PriceCatalog {

    /** Explicit unit prices keyed by SKU or by {@code storeId:sku}. */
    private Map<String, Long> prices = new LinkedHashMap<>();

    /** Price used for a SKU that has no explicit entry; defaults to 1000 minor units. */
    private long defaultUnitPriceMinor = 1000L;

    /**
     * Returns the unit price of one SKU in minor currency units.
     *
     * @param storeId store identifier, used for a store-specific override
     * @param sku stock keeping unit
     * @return positive unit price in minor units
     */
    public long unitPriceMinor(String storeId, String sku) {
        Objects.requireNonNull(sku, "sku");
        Long storePrice = storeId == null || storeId.isBlank() ? null : prices.get(storeId + ":" + sku);
        Long price = storePrice != null ? storePrice : prices.get(sku);
        long resolved = price != null ? price : defaultUnitPriceMinor;
        if (resolved <= 0) {
            throw new IllegalStateException("Catalog price must be positive for SKU " + sku);
        }
        return resolved;
    }

    public Map<String, Long> getPrices() {
        return prices;
    }

    public void setPrices(Map<String, Long> prices) {
        this.prices = prices == null ? new LinkedHashMap<>() : new LinkedHashMap<>(prices);
    }

    public long getDefaultUnitPriceMinor() {
        return defaultUnitPriceMinor;
    }

    public void setDefaultUnitPriceMinor(long defaultUnitPriceMinor) {
        this.defaultUnitPriceMinor = defaultUnitPriceMinor;
    }
}
