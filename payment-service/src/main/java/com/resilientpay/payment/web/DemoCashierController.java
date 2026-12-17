package com.resilientpay.payment.web;

import com.resilientpay.payment.domain.refund.RefundFailureKind;
import com.resilientpay.payment.persistence.entity.StoreInventoryEntity;
import com.resilientpay.payment.persistence.repository.StoreInventoryRepository;
import com.resilientpay.payment.service.DemoCashierService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Demo-only endpoints backing the cashier POS page. */
@RestController
@Profile("demo")
@RequestMapping("/api/v1/demo/cashier")
public class DemoCashierController {

    private static final List<String> DEMO_SKUS = List.of("SKU-1", "SKU-2", "SKU-3");
    private static final int DEMO_ALLOCATED_QTY = 1000;
    private static final Duration TOKEN_TTL = Duration.ofHours(1);

    private final TokenService tokens;
    private final StoreInventoryRepository inventory;
    private final DemoCashierService cashier;
    private final Clock clock;

    public DemoCashierController(
            TokenService tokens,
            StoreInventoryRepository inventory,
            DemoCashierService cashier,
            Clock clock) {
        this.tokens = Objects.requireNonNull(tokens, "tokens");
        this.inventory = Objects.requireNonNull(inventory, "inventory");
        this.cashier = Objects.requireNonNull(cashier, "cashier");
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

    @PostMapping("/orders/{orderNo}/pay-success")
    public DemoCashierService.SimulationResult paySuccess(@PathVariable String orderNo) {
        return cashier.simulatePayment(orderNo, true);
    }

    @PostMapping("/orders/{orderNo}/pay-failed")
    public DemoCashierService.SimulationResult payFailed(@PathVariable String orderNo) {
        return cashier.simulatePayment(orderNo, false);
    }

    @PostMapping("/orders/{orderNo}/refund-success")
    public DemoCashierService.SimulationResult refundSuccess(
            @PathVariable String orderNo, @Valid @RequestBody RefundSuccessRequest request) {
        return cashier.simulateRefund(orderNo, request.refundId(), true, null);
    }

    @PostMapping("/orders/{orderNo}/refund-failed")
    public DemoCashierService.SimulationResult refundFailed(
            @PathVariable String orderNo, @Valid @RequestBody RefundFailureRequest request) {
        return cashier.simulateRefund(
                orderNo, request.refundId(), false, request.failureKind());
    }

    @PostMapping("/orders/{orderNo}/callbacks")
    public DemoCashierService.SimulationResult callback(
            @PathVariable String orderNo, @Valid @RequestBody CallbackRequest request) {
        return cashier.simulateCallback(
                orderNo,
                new DemoCashierService.CallbackSpec(
                        request.type(),
                        request.refundId(),
                        request.amountMinor(),
                        request.merchantId(),
                        request.channelTxId(),
                        request.failureCode(),
                        request.failureKind()));
    }

    @GetMapping("/orders/{orderNo}/trace")
    public DemoCashierService.OrderTrace trace(@PathVariable String orderNo) {
        return cashier.trace(orderNo);
    }

    private void seedDemoInventory(String storeId) {
        for (String sku : DEMO_SKUS) {
            inventory
                    .findByStoreIdAndSku(storeId, sku)
                    .orElseGet(
                            () -> {
                                StoreInventoryEntity pool = new StoreInventoryEntity();
                                pool.setStoreId(storeId);
                                pool.setSku(sku);
                                pool.setAllocatedQty(DEMO_ALLOCATED_QTY);
                                pool.setPosHoldQty(0);
                                pool.setOnlineHoldQty(0);
                                pool.setSafetyStock(0);
                                return inventory.saveAndFlush(pool);
                            });
        }
    }

    /** Session bootstrap request for the demo cashier page. */
    public record SessionRequest(
            @NotBlank @Size(max = 64) String storeId,
            @NotBlank @Size(max = 64) String terminalId) {}

    /** Session bootstrap response carrying a short-lived POS token. */
    public record SessionResponse(
            String token, Instant expiresAt, String storeId, String terminalId) {}

    /** Request to simulate a successful refund callback. */
    public record RefundSuccessRequest(@NotBlank String refundId) {}

    /** Request to simulate a failed refund callback. */
    public record RefundFailureRequest(
            @NotBlank String refundId, RefundFailureKind failureKind) {}

    /** Request to simulate a gateway callback with optional payload overrides. */
    public record CallbackRequest(
            @NotBlank String type,
            @Size(max = 128) String refundId,
            @Min(1) Long amountMinor,
            @Size(max = 64) String merchantId,
            @Size(max = 128) String channelTxId,
            @Size(max = 64) String failureCode,
            RefundFailureKind failureKind) {}
}
