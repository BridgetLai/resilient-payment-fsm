package com.resilientpay.payment.config;

import com.resilientpay.payment.domain.order.OrderLineMode;
import com.resilientpay.payment.domain.order.TerminalType;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Server-side terminal policy configuration.
 *
 * <p>Binds the {@code orders.*} keys. The shipped defaults reproduce the original POS behaviour
 * while allowing web/H5/API clients to omit retail context and use amount-only orders.
 */
@Component
@ConfigurationProperties(prefix = "orders")
public class OrderTerminalProperties {

    /** Terminal type used when neither the credential nor the request names one. */
    private TerminalType defaultTerminalType = TerminalType.POS;

    /** Policies keyed by terminal type. */
    private Map<TerminalType, TerminalPolicy> terminalPolicies = defaultPolicies();

    public OrderTerminalProperties() {}

    /** Returns the policy for a terminal type, or {@code null} when none is configured. */
    public TerminalPolicy policyFor(TerminalType terminalType) {
        return terminalPolicies == null ? null : terminalPolicies.get(terminalType);
    }

    public TerminalType getDefaultTerminalType() {
        return defaultTerminalType;
    }

    public void setDefaultTerminalType(TerminalType defaultTerminalType) {
        this.defaultTerminalType =
                Objects.requireNonNull(defaultTerminalType, "defaultTerminalType must not be null");
    }

    public Map<TerminalType, TerminalPolicy> getTerminalPolicies() {
        return terminalPolicies;
    }

    public void setTerminalPolicies(Map<TerminalType, TerminalPolicy> terminalPolicies) {
        this.terminalPolicies =
                terminalPolicies == null ? new LinkedHashMap<>() : new LinkedHashMap<>(terminalPolicies);
    }

    private static Map<TerminalType, TerminalPolicy> defaultPolicies() {
        Map<TerminalType, TerminalPolicy> policies = new LinkedHashMap<>();
        policies.put(
                TerminalType.POS,
                new TerminalPolicy(
                        new LinkedHashSet<>(Set.of(OrderLineMode.SKU_LINES)),
                        InventoryMode.LOCAL,
                        true,
                        true,
                        true));
        for (TerminalType type : new TerminalType[] {TerminalType.WEB, TerminalType.H5, TerminalType.API}) {
            policies.put(
                    type,
                    new TerminalPolicy(
                            new LinkedHashSet<>(
                                    Set.of(OrderLineMode.SKU_LINES, OrderLineMode.AMOUNT_ONLY)),
                            InventoryMode.NONE,
                            false,
                            false,
                            false));
        }
        return policies;
    }

    /** Mutable policy bean for configuration binding. */
    public static class TerminalPolicy {

        private Set<OrderLineMode> allowedLineModes = new LinkedHashSet<>();
        private InventoryMode inventoryMode = InventoryMode.NONE;
        private boolean requireStore;
        private boolean requireTerminal;
        private boolean requireBasket;

        public TerminalPolicy() {}

        public TerminalPolicy(
                Set<OrderLineMode> allowedLineModes,
                InventoryMode inventoryMode,
                boolean requireStore,
                boolean requireTerminal,
                boolean requireBasket) {
            this.allowedLineModes =
                    allowedLineModes == null ? new LinkedHashSet<>() : new LinkedHashSet<>(allowedLineModes);
            this.inventoryMode =
                    Objects.requireNonNull(inventoryMode, "inventoryMode must not be null");
            this.requireStore = requireStore;
            this.requireTerminal = requireTerminal;
            this.requireBasket = requireBasket;
        }

        public Set<OrderLineMode> getAllowedLineModes() {
            return allowedLineModes;
        }

        public void setAllowedLineModes(Set<OrderLineMode> allowedLineModes) {
            this.allowedLineModes =
                    allowedLineModes == null ? new LinkedHashSet<>() : new LinkedHashSet<>(allowedLineModes);
        }

        public InventoryMode getInventoryMode() {
            return inventoryMode;
        }

        public void setInventoryMode(InventoryMode inventoryMode) {
            this.inventoryMode =
                    Objects.requireNonNull(inventoryMode, "inventoryMode must not be null");
        }

        public boolean isRequireStore() {
            return requireStore;
        }

        public void setRequireStore(boolean requireStore) {
            this.requireStore = requireStore;
        }

        public boolean isRequireTerminal() {
            return requireTerminal;
        }

        public void setRequireTerminal(boolean requireTerminal) {
            this.requireTerminal = requireTerminal;
        }

        public boolean isRequireBasket() {
            return requireBasket;
        }

        public void setRequireBasket(boolean requireBasket) {
            this.requireBasket = requireBasket;
        }
    }
}
