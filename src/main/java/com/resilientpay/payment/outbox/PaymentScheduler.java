package com.resilientpay.payment.outbox;

import com.resilientpay.payment.service.DuplicatePaymentReconciler;
import com.resilientpay.payment.service.RefundReconciliationService;
import com.resilientpay.payment.service.ReservationReaper;
import java.util.Objects;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Production schedule for the gateway-side workers.
 *
 * <p>Each worker is independently switchable through {@code payment.scheduler.enabled} so tests can
 * invoke the workers deterministically. The intervals are configuration-driven; defaults are short
 * enough for a demo and can be widened in production.
 */
@Component
public class PaymentScheduler {

    private final OutboxSweeper outboxSweeper;
    private final StalePaymentScanner staleScanner;
    private final ReservationReaper reservationReaper;
    private final DuplicatePaymentReconciler duplicateReconciler;
    private final InventoryCommandProcessor inventoryCommandProcessor;
    private final RefundReconciliationService refundReconciliation;
    private final boolean enabled;

    public PaymentScheduler(
            OutboxSweeper outboxSweeper,
            StalePaymentScanner staleScanner,
            ReservationReaper reservationReaper,
            DuplicatePaymentReconciler duplicateReconciler,
            InventoryCommandProcessor inventoryCommandProcessor,
            RefundReconciliationService refundReconciliation,
            @Value("${payment.scheduler.enabled:true}") boolean enabled) {
        this.outboxSweeper = Objects.requireNonNull(outboxSweeper, "outboxSweeper");
        this.staleScanner = Objects.requireNonNull(staleScanner, "staleScanner");
        this.reservationReaper = Objects.requireNonNull(reservationReaper, "reservationReaper");
        this.duplicateReconciler =
                Objects.requireNonNull(duplicateReconciler, "duplicateReconciler");
        this.inventoryCommandProcessor =
                Objects.requireNonNull(inventoryCommandProcessor, "inventoryCommandProcessor");
        this.refundReconciliation =
                Objects.requireNonNull(refundReconciliation, "refundReconciliation");
        this.enabled = enabled;
    }

    @Scheduled(fixedDelayString = "${payment.scheduler.outbox-sweep-ms:5000}")
    public void sweepOutbox() {
        if (enabled) {
            runOutboxSweep();
        }
    }

    /** Runs one gateway-outbox sweep regardless of the schedule toggle. */
    void runOutboxSweep() {
        outboxSweeper.sweep();
    }

    @Scheduled(fixedDelayString = "${payment.scheduler.stale-scan-ms:10000}")
    public void scanStalePayments() {
        if (enabled) {
            staleScanner.scan();
        }
    }

    @Scheduled(fixedDelayString = "${payment.scheduler.reservation-reap-ms:60000}")
    public void reapReservations() {
        if (enabled) {
            reservationReaper.reap();
        }
    }

    @Scheduled(fixedDelayString = "${payment.scheduler.duplicate-scan-ms:60000}")
    public void reconcileDuplicates() {
        if (enabled) {
            duplicateReconciler.scan();
        }
    }

    @Scheduled(fixedDelayString = "${payment.scheduler.inventory-sweep-ms:5000}")
    public void sweepInventoryCommands() {
        if (enabled) {
            inventoryCommandProcessor.sweep();
        }
    }

    @Scheduled(fixedDelayString = "${payment.scheduler.refund-reconciliation-ms:60000}")
    public void reconcileRefunds() {
        if (enabled) {
            refundReconciliation.sweep();
        }
    }
}
