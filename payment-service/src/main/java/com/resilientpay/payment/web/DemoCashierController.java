package com.resilientpay.payment.web;

import com.resilientpay.payment.persistence.entity.StoreInventoryEntity;
import com.resilientpay.payment.persistence.repository.StoreInventoryRepository;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Demo-only endpoints backing the cashier POS page. */
@RestController
@Profile("demo")
@RequestMapping("/api/v1/demo/cashier")
public class DemoCashierController {

    private static final String DEMO_SKU = "SKU-1";
    private static final int DEMO_ALLOCATED_QTY = 1000;
    private static final Duration TOKEN_TTL = Duration.ofHours(1);

    private final TokenService tokens;
    private final StoreInventoryRepository inventory;
    private final Clock clock;

    public DemoCashierController(
            TokenService tokens, StoreInventoryRepository inventory, Clock clock) {
        this.tokens = Objects.requireNonNull(tokens, "tokens");
        this.inventory = Objects.requireNonNull(inventory, "inventory");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    @PostMapping("/session")
    public SessionResponse session(@Valid @RequestBody SessionRequest request) {
        Instant expiresAt = clock.instant().plus(TOKEN_TTL);
        String token =
                tokens.issuePos(null, request.storeId(), request.terminalId(), expiresAt);
        seedDemoInventory(request.storeId());
        return new SessionResponse(
                token, expiresAt, request.storeId(), request.terminalId());
    }

    private void seedDemoInventory(String storeId) {
        StoreInventoryEntity pool =
                inventory
                        .findByStoreIdAndSku(storeId, DEMO_SKU)
                        .orElseGet(StoreInventoryEntity::new);
        pool.setStoreId(storeId);
        pool.setSku(DEMO_SKU);
        pool.setAllocatedQty(DEMO_ALLOCATED_QTY);
        pool.setPosHoldQty(0);
        pool.setOnlineHoldQty(0);
        pool.setSafetyStock(0);
        inventory.saveAndFlush(pool);
    }

    /** Session bootstrap request for the demo cashier page. */
    public record SessionRequest(
            @NotBlank @Size(max = 64) String storeId,
            @NotBlank @Size(max = 64) String terminalId) {}

    /** Session bootstrap response carrying a short-lived POS token. */
    public record SessionResponse(
            String token, Instant expiresAt, String storeId, String terminalId) {}
}
