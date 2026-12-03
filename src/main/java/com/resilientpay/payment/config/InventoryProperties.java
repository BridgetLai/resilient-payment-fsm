package com.resilientpay.payment.config;

import java.util.Objects;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Inventory policy configuration.
 *
 * <p>Binds the {@code inventory.*} keys. The conflict policy decides what happens when the local
 * store pool cannot cover a POS reservation because units are promised to online orders. The
 * default, {@link ConflictPolicy#PHYSICAL_PRIORITY}, lets the in-store sale win and records the
 * shortfall for downstream re-sourcing; {@link ConflictPolicy#REJECT} refuses the sale instead.
 */
@Component
@ConfigurationProperties(prefix = "inventory")
public class InventoryProperties {

    /** How a shortfall against online-held units is resolved. */
    public enum ConflictPolicy {
        /** The customer has the goods, so the sale proceeds and the shortfall is recorded. */
        PHYSICAL_PRIORITY,
        /** Any shortfall rejects the sale with insufficient store stock. */
        REJECT
    }

    /** Conflict policy applied when the unreserved local allocation is short. */
    private ConflictPolicy conflictPolicy = ConflictPolicy.PHYSICAL_PRIORITY;

    public ConflictPolicy getConflictPolicy() {
        return conflictPolicy;
    }

    public void setConflictPolicy(ConflictPolicy conflictPolicy) {
        this.conflictPolicy =
                Objects.requireNonNull(conflictPolicy, "conflictPolicy must not be null");
    }
}
