package com.resilientpay.payment.gateway;

import com.resilientpay.payment.config.GatewayProperties;
import com.resilientpay.payment.domain.order.ObservationStatus;
import com.resilientpay.payment.gateway.GatewayCloseResult.CloseOutcome;
import com.resilientpay.payment.gateway.GatewayRefundResult.RefundAcceptance;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.stereotype.Component;

/**
 * Deterministic in-memory payment gateway used as the default adapter for tests and demos.
 *
 * <p>The fake performs no network or filesystem I/O. Tests script a payment observation, close
 * outcome, or refund result per order/refund id; a global {@link GatewayMode} simulates a provider
 * outage for every call. Observations are stamped with the injected {@link Clock}, so time-based
 * assertions stay deterministic.
 *
 * <p>Scripted values take precedence over defaults: an unscripted payment query reports
 * {@code UNPAID}, an unscripted close reports {@code CLOSED}, and an unscripted refund submission
 * is accepted.
 */
@Component
public class FakePaymentGateway implements PaymentGatewayAdapter {

    private final Clock clock;
    private final GatewayProperties properties;

    private final AtomicReference<GatewayMode> mode;
    private final ConcurrentMap<String, GatewayInitiationResult> initiations =
            new ConcurrentHashMap<>();
    private final ConcurrentMap<String, GatewayPaymentObservation> payments = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, GatewayCloseResult> closeResults = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, GatewayRefundResult> refundResults = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, GatewayRefundObservation> refundObservations =
            new ConcurrentHashMap<>();
    private final ConcurrentMap<String, GatewayRefundResult> lastRefundResults =
            new ConcurrentHashMap<>();
    private final AtomicReference<GatewayCloseResult> defaultCloseResult = new AtomicReference<>();
    private final AtomicReference<InitiatePaymentCommand> lastInitiationCommand =
            new AtomicReference<>();
    private final AtomicReference<GatewayRefundResult> defaultRefundResult = new AtomicReference<>();

    private final AtomicInteger initiateCalls = new AtomicInteger();
    private final AtomicInteger queryCalls = new AtomicInteger();
    private final AtomicInteger closeCalls = new AtomicInteger();
    private final AtomicInteger refundCalls = new AtomicInteger();
    private final AtomicInteger refundQueryCalls = new AtomicInteger();

    public FakePaymentGateway(Clock clock, GatewayProperties properties) {
        this.clock = Objects.requireNonNull(clock, "clock");
        this.properties = Objects.requireNonNull(properties, "properties");
        this.mode = new AtomicReference<>(properties.getMode());
    }

    @Override
    public String channel() {
        return properties.getDefaultChannel();
    }

    @Override
    public GatewayInitiationResult initiatePayment(InitiatePaymentCommand command) {
        initiateCalls.incrementAndGet();
        Objects.requireNonNull(command, "command");
        lastInitiationCommand.set(command);
        String normalizedOrderNo = requireOrderNo(command.orderNo());
        if (mode.get() == GatewayMode.DOWN) {
            return GatewayInitiationResult.retryable("GATEWAY_DOWN");
        }
        GatewayInitiationResult existing = initiations.get(normalizedOrderNo);
        if (existing != null) {
            return existing;
        }
        GatewayInitiationResult accepted =
                GatewayInitiationResult.accepted(
                        "fake-tx-" + normalizedOrderNo,
                        "fake://pay/" + normalizedOrderNo,
                        clock.instant().plus(Duration.ofMinutes(5)));
        GatewayInitiationResult previous = initiations.putIfAbsent(normalizedOrderNo, accepted);
        return previous != null ? previous : accepted;
    }

    @Override
    public GatewayPaymentObservation queryPayment(String orderNo) {
        queryCalls.incrementAndGet();
        String normalizedOrderNo = requireOrderNo(orderNo);
        Instant observedAt = clock.instant();
        if (mode.get() == GatewayMode.DOWN) {
            return GatewayPaymentObservation.unreachable(normalizedOrderNo)
                    .withObservedAt(observedAt);
        }
        GatewayPaymentObservation observation = payments.get(normalizedOrderNo);
        if (observation == null) {
            observation = GatewayPaymentObservation.unpaid(normalizedOrderNo);
        }
        return observation.withObservedAt(observedAt);
    }

    @Override
    public GatewayCloseResult closeOrder(String orderNo) {
        closeCalls.incrementAndGet();
        String normalizedOrderNo = requireOrderNo(orderNo);
        if (mode.get() == GatewayMode.DOWN) {
            return GatewayCloseResult.retryableFailure();
        }
        GatewayCloseResult result = closeResults.get(normalizedOrderNo);
        if (result == null) {
            result = defaultCloseResult.get();
        }
        if (result == null) {
            result = GatewayCloseResult.closed();
        }
        return restamp(result);
    }

    @Override
    public GatewayRefundResult refund(RefundCommand command) {
        refundCalls.incrementAndGet();
        Objects.requireNonNull(command, "command");
        if (mode.get() == GatewayMode.DOWN) {
            return GatewayRefundResult.retryable("GATEWAY_DOWN");
        }
        GatewayRefundResult result = refundResults.get(command.refundId());
        if (result == null) {
            result = defaultRefundResult.get();
        }
        if (result == null) {
            result = GatewayRefundResult.accepted();
        }
        lastRefundResults.put(command.refundId(), result);
        return result;
    }

    @Override
    public GatewayRefundObservation queryRefund(String refundId) {
        refundQueryCalls.incrementAndGet();
        String normalizedRefundId = requireRefundId(refundId);
        Instant observedAt = clock.instant();
        if (mode.get() == GatewayMode.DOWN) {
            return GatewayRefundObservation.unreachable(normalizedRefundId)
                    .withObservedAt(observedAt);
        }
        GatewayRefundObservation observation = refundObservations.get(normalizedRefundId);
        if (observation != null) {
            return observation.withObservedAt(observedAt);
        }
        GatewayRefundResult result = lastRefundResults.get(normalizedRefundId);
        if (result == null) {
            return GatewayRefundObservation.notFound(normalizedRefundId).withObservedAt(observedAt);
        }
        return switch (result.acceptance()) {
            case ACCEPTED ->
                    GatewayRefundObservation.processing(normalizedRefundId)
                            .withObservedAt(observedAt);
            case NON_RETRYABLE_REJECTION ->
                    GatewayRefundObservation.failed(normalizedRefundId, result.failureCode())
                            .withObservedAt(observedAt);
            case RETRYABLE_FAILURE ->
                    GatewayRefundObservation.notFound(normalizedRefundId)
                            .withObservedAt(observedAt);
        };
    }

    /**
     * Scripts the payment observation returned by {@link #queryPayment(String)}.
     *
     * @param orderNo merchant order number
     * @param observation observation to return
     */
    public void script(String orderNo, GatewayPaymentObservation observation) {
        payments.put(requireOrderNo(orderNo), Objects.requireNonNull(observation, "observation"));
    }

    /**
     * Scripts a payment observation from a scenario name, with a zero captured amount.
     *
     * @param scenario scenario to script
     * @param orderNo merchant order number
     */
    public void script(GatewayScenario scenario, String orderNo) {
        script(scenario, orderNo, 0L);
    }

    /**
     * Scripts a payment observation from a scenario name.
     *
     * @param scenario scenario to script
     * @param orderNo merchant order number
     * @param paidAmountMinor captured amount for a {@link GatewayScenario#PAID} scenario
     */
    public void script(GatewayScenario scenario, String orderNo, long paidAmountMinor) {
        Objects.requireNonNull(scenario, "scenario");
        String normalizedOrderNo = requireOrderNo(orderNo);
        GatewayPaymentObservation observation =
                switch (scenario) {
                    case PAID -> paidObservation(normalizedOrderNo, paidAmountMinor);
                    case UNPAID, PAY_FAILED -> GatewayPaymentObservation.unpaid(normalizedOrderNo);
                    case CLOSED -> GatewayPaymentObservation.closed(normalizedOrderNo);
                    case UNREACHABLE -> GatewayPaymentObservation.unreachable(normalizedOrderNo);
                };
        script(normalizedOrderNo, observation);
    }

    /**
     * Scripts a payment observation from a gateway observation status.
     *
     * @param status status to script
     * @param orderNo merchant order number
     */
    public void script(ObservationStatus status, String orderNo) {
        Objects.requireNonNull(status, "status");
        String normalizedOrderNo = requireOrderNo(orderNo);
        GatewayPaymentObservation observation =
                switch (status) {
                    case PAID -> paidObservation(normalizedOrderNo, 0L);
                    case UNPAID -> GatewayPaymentObservation.unpaid(normalizedOrderNo);
                    case CLOSED -> GatewayPaymentObservation.closed(normalizedOrderNo);
                    case UNREACHABLE -> GatewayPaymentObservation.unreachable(normalizedOrderNo);
                };
        script(normalizedOrderNo, observation);
    }

    /**
     * Scripts one close outcome for every order.
     *
     * @param outcome outcome to return
     */
    public void scriptClose(CloseOutcome outcome) {
        scriptClose(outcome, null);
    }

    /**
     * Scripts one close outcome with an attached payment observation for every order.
     *
     * @param outcome outcome to return
     * @param payment payment observation attached to an {@link CloseOutcome#ALREADY_PAID} result
     */
    public void scriptClose(CloseOutcome outcome, GatewayPaymentObservation payment) {
        defaultCloseResult.set(
                new GatewayCloseResult(
                        Objects.requireNonNull(outcome, "outcome"), payment));
    }

    /**
     * Scripts a close outcome for one order.
     *
     * @param orderNo merchant order number
     * @param outcome outcome to return
     */
    public void scriptClose(String orderNo, CloseOutcome outcome) {
        scriptClose(orderNo, outcome, null);
    }

    /**
     * Scripts a close outcome with an attached payment observation for one order.
     *
     * @param orderNo merchant order number
     * @param outcome outcome to return
     * @param payment payment observation attached to an {@link CloseOutcome#ALREADY_PAID} result
     */
    public void scriptClose(
            String orderNo, CloseOutcome outcome, GatewayPaymentObservation payment) {
        closeResults.put(
                requireOrderNo(orderNo),
                new GatewayCloseResult(Objects.requireNonNull(outcome, "outcome"), payment));
    }

    /**
     * Scripts one refund acceptance value for every refund.
     *
     * @param acceptance acceptance to return
     */
    public void scriptRefund(RefundAcceptance acceptance) {
        defaultRefundResult.set(scriptedRefundResult(acceptance));
    }

    /**
     * Scripts one complete refund result for every refund.
     *
     * @param result refund result to return
     */
    public void scriptRefund(GatewayRefundResult result) {
        defaultRefundResult.set(Objects.requireNonNull(result, "result"));
    }

    /**
     * Scripts a refund acceptance for one refund id.
     *
     * @param refundId refund id used as the gateway idempotency key
     * @param acceptance acceptance to return
     */
    public void scriptRefund(String refundId, RefundAcceptance acceptance) {
        refundResults.put(requireRefundId(refundId), scriptedRefundResult(acceptance));
    }

    /**
     * Scripts a complete refund result for one refund id.
     *
     * @param refundId refund id used as the gateway idempotency key
     * @param result refund result to return
     */
    public void scriptRefund(String refundId, GatewayRefundResult result) {
        refundResults.put(
                requireRefundId(refundId), Objects.requireNonNull(result, "result"));
    }

    /**
     * Scripts the refund observation returned by {@link #queryRefund(String)}.
     *
     * @param refundId refund id used as the gateway idempotency key
     * @param observation observation to return
     */
    public void scriptRefundObservation(String refundId, GatewayRefundObservation observation) {
        refundObservations.put(
                requireRefundId(refundId), Objects.requireNonNull(observation, "observation"));
    }

    /**
     * Sets the global availability mode.
     *
     * @param newMode availability mode
     */
    public void setMode(GatewayMode newMode) {
        mode.set(Objects.requireNonNull(newMode, "mode"));
    }

    /**
     * Returns the current global availability mode.
     *
     * @return availability mode
     */
    public GatewayMode mode() {
        return mode.get();
    }

    /** Returns the last initiation command received, or {@code null} before the first call. */
    public InitiatePaymentCommand lastInitiationCommand() {
        return lastInitiationCommand.get();
    }

    /** Returns the number of {@link #initiatePayment(InitiatePaymentCommand)} calls. */
    public int initiateCalls() {
        return initiateCalls.get();
    }

    /** Returns the number of {@link #queryPayment(String)} calls. */
    public int queryCalls() {
        return queryCalls.get();
    }

    /** Returns the number of {@link #closeOrder(String)} calls. */
    public int closeCalls() {
        return closeCalls.get();
    }

    /** Returns the number of {@link #refund(RefundCommand)} calls. */
    public int refundCalls() {
        return refundCalls.get();
    }

    /** Returns the number of {@link #queryRefund(String)} calls. */
    public int refundQueryCalls() {
        return refundQueryCalls.get();
    }

    /** Clears all scripts and counters and restores the configured availability mode. */
    public void reset() {
        lastInitiationCommand.set(null);
        initiations.clear();
        payments.clear();
        closeResults.clear();
        refundResults.clear();
        refundObservations.clear();
        lastRefundResults.clear();
        defaultCloseResult.set(null);
        defaultRefundResult.set(null);
        initiateCalls.set(0);
        queryCalls.set(0);
        closeCalls.set(0);
        refundCalls.set(0);
        refundQueryCalls.set(0);
        mode.set(properties.getMode());
    }

    private GatewayPaymentObservation paidObservation(String orderNo, long amountMinor) {
        return GatewayPaymentObservation.paid(
                orderNo,
                "fake-tx-" + orderNo,
                amountMinor,
                properties.getMerchantId(),
                properties.getCurrency(),
                clock.instant());
    }

    private GatewayCloseResult restamp(GatewayCloseResult result) {
        if (result.payment() == null) {
            return result;
        }
        return new GatewayCloseResult(
                result.outcome(), result.payment().withObservedAt(clock.instant()));
    }

    private static GatewayRefundResult scriptedRefundResult(RefundAcceptance acceptance) {
        Objects.requireNonNull(acceptance, "acceptance");
        return switch (acceptance) {
            case ACCEPTED -> GatewayRefundResult.accepted();
            case RETRYABLE_FAILURE -> GatewayRefundResult.retryable("SCRIPTED_RETRYABLE_FAILURE");
            case NON_RETRYABLE_REJECTION ->
                    GatewayRefundResult.rejected("SCRIPTED_NON_RETRYABLE_REJECTION");
        };
    }

    private static String requireOrderNo(String orderNo) {
        if (orderNo == null || orderNo.isBlank()) {
            throw new IllegalArgumentException("orderNo must not be blank");
        }
        return orderNo;
    }

    private static String requireRefundId(String refundId) {
        if (refundId == null || refundId.isBlank()) {
            throw new IllegalArgumentException("refundId must not be blank");
        }
        return refundId;
    }
}
