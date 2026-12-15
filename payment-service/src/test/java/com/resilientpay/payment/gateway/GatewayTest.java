package com.resilientpay.payment.gateway;

import static com.resilientpay.payment.gateway.GatewayCloseResult.CloseOutcome.ALREADY_PAID;
import static com.resilientpay.payment.gateway.GatewayCloseResult.CloseOutcome.CLOSED;
import static com.resilientpay.payment.gateway.GatewayCloseResult.CloseOutcome.NEEDS_QUERY;
import static com.resilientpay.payment.gateway.GatewayCloseResult.CloseOutcome.NON_RETRYABLE_FAILURE;
import static com.resilientpay.payment.gateway.GatewayCloseResult.CloseOutcome.RETRYABLE_FAILURE;
import static com.resilientpay.payment.gateway.GatewayRefundResult.RefundAcceptance.ACCEPTED;
import static com.resilientpay.payment.gateway.GatewayRefundResult.RefundAcceptance.NON_RETRYABLE_REJECTION;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.resilientpay.payment.channel.jdpay.JdPayCodeMapper;
import com.resilientpay.payment.config.GatewayProperties;
import com.resilientpay.payment.domain.order.ObservationStatus;
import com.resilientpay.payment.domain.refund.RefundFailureKind;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for the gateway port, the deterministic fake, and the JD Pay code mapping.
 *
 * <p>The fake performs no I/O; every result is scripted through its public API so the tests are
 * deterministic and independent of Spring or the network.
 */
class GatewayTest {

    private static final String ORDER = "S001-T07-20261203-0001";
    private static final String REFUND_ID = "RF-1";
    private static final Instant NOW = Instant.parse("2026-12-03T10:15:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    private FakePaymentGateway gateway;

    @BeforeEach
    void setUp() {
        gateway = new FakePaymentGateway(CLOCK, new GatewayProperties());
    }

    @Test
    void jdPayCodesMapToDomainResults() {
        assertThat(JdPayCodeMapper.mapCloseCode("0000", "")).isEqualTo(CLOSED);
        assertThat(JdPayCodeMapper.mapCloseCode("JMPT100006", "")).isEqualTo(ALREADY_PAID);
        assertThat(JdPayCodeMapper.mapCloseCode("00001", "")).isEqualTo(NEEDS_QUERY);
        assertThat(JdPayCodeMapper.mapCloseCode("00008", "")).isEqualTo(NON_RETRYABLE_FAILURE);
        assertThat(JdPayCodeMapper.mapCloseCode("99998", "")).isEqualTo(NEEDS_QUERY);
    }

    @Test
    void jdPayCloseCodeGroupsAreMappedExplicitly() {
        assertThat(JdPayCodeMapper.mapCloseCode("JMPT100005", "")).isEqualTo(CLOSED);
        assertThat(JdPayCodeMapper.mapCloseCode("JMPT100007", "")).isEqualTo(CLOSED);
        assertThat(JdPayCodeMapper.mapCloseCode("CASH000039", "")).isEqualTo(CLOSED);
        assertThat(JdPayCodeMapper.mapCloseCode("JMPT300023", "")).isEqualTo(ALREADY_PAID);
        assertThat(JdPayCodeMapper.mapCloseCode("JMPT100016", "")).isEqualTo(NEEDS_QUERY);
        assertThat(JdPayCodeMapper.mapCloseCode("99999", "")).isEqualTo(NEEDS_QUERY);
        assertThat(JdPayCodeMapper.mapCloseCode("00007", "")).isEqualTo(NEEDS_QUERY);
        assertThat(JdPayCodeMapper.mapCloseCode("00019", "")).isEqualTo(NEEDS_QUERY);
        assertThat(JdPayCodeMapper.mapCloseCode("00052", "")).isEqualTo(NEEDS_QUERY);
        assertThat(JdPayCodeMapper.mapCloseCode("00002", "")).isEqualTo(NON_RETRYABLE_FAILURE);
        assertThat(JdPayCodeMapper.mapCloseCode("00003", "")).isEqualTo(NON_RETRYABLE_FAILURE);
        assertThat(JdPayCodeMapper.mapCloseCode("00004", "")).isEqualTo(NON_RETRYABLE_FAILURE);
        assertThat(JdPayCodeMapper.mapCloseCode("00005", "")).isEqualTo(NON_RETRYABLE_FAILURE);
        assertThat(JdPayCodeMapper.mapCloseCode("00006", "")).isEqualTo(RETRYABLE_FAILURE);
    }

    @Test
    void unknownCloseCodesQueryInsteadOfAssumingClosed() {
        assertThat(JdPayCodeMapper.mapCloseCode("VENDOR-NEW-CODE", "")).isEqualTo(NEEDS_QUERY);
        assertThat(JdPayCodeMapper.mapCloseCode("", "")).isEqualTo(NEEDS_QUERY);
        assertThat(JdPayCodeMapper.mapCloseCode(null, null)).isEqualTo(NEEDS_QUERY);
    }

    @Test
    void jdPayRefundCodesMapToAcceptance() {
        assertThat(JdPayCodeMapper.mapRefundCode("0000", "")).isEqualTo(ACCEPTED);
        assertThat(JdPayCodeMapper.mapRefundCode("00002", "")).isEqualTo(NON_RETRYABLE_REJECTION);
        assertThat(JdPayCodeMapper.mapRefundCode("00003", "")).isEqualTo(NON_RETRYABLE_REJECTION);
        assertThat(JdPayCodeMapper.mapRefundCode("00004", "")).isEqualTo(NON_RETRYABLE_REJECTION);
        assertThat(JdPayCodeMapper.mapRefundCode("00008", "")).isEqualTo(NON_RETRYABLE_REJECTION);
        assertThat(JdPayCodeMapper.mapRefundCode("JMPT100005", ""))
                .isEqualTo(NON_RETRYABLE_REJECTION);
        assertThat(JdPayCodeMapper.mapRefundCode("00001", ""))
                .isEqualTo(GatewayRefundResult.RefundAcceptance.RETRYABLE_FAILURE);
        assertThat(JdPayCodeMapper.mapRefundCode("99998", ""))
                .isEqualTo(GatewayRefundResult.RefundAcceptance.RETRYABLE_FAILURE);
        assertThat(JdPayCodeMapper.mapRefundCode("00005", ""))
                .isEqualTo(NON_RETRYABLE_REJECTION);
        assertThat(JdPayCodeMapper.mapRefundCode("00006", ""))
                .isEqualTo(GatewayRefundResult.RefundAcceptance.RETRYABLE_FAILURE);
        assertThat(JdPayCodeMapper.mapRefundFailureKind("00006", ""))
                .isEqualTo(RefundFailureKind.RETRYABLE);
        assertThat(JdPayCodeMapper.mapRefundFailureKind("00002", ""))
                .isEqualTo(RefundFailureKind.NON_RETRYABLE);
        assertThat(JdPayCodeMapper.mapRefundFailureKind("VENDOR-NEW-CODE", ""))
                .isEqualTo(RefundFailureKind.NON_RETRYABLE);
        assertThat(JdPayCodeMapper.mapRefundCode("VENDOR-NEW-CODE", ""))
                .isEqualTo(NON_RETRYABLE_REJECTION);
    }

    @Test
    void fakeGatewayCanScriptOutageAndPayment() {
        gateway.script(ORDER, GatewayPaymentObservation.paid(ORDER, "tx-1", 12800));

        var observation = gateway.queryPayment(ORDER);
        assertThat(observation.status()).isEqualTo(ObservationStatus.PAID);
        assertThat(observation.paidAmountMinor()).isEqualTo(12800L);
        assertThat(observation.orderNo()).isEqualTo(ORDER);
        assertThat(observation.channelTxId()).isEqualTo("tx-1");
        assertThat(observation.observedAt()).isEqualTo(NOW);

        gateway.setMode(GatewayMode.DOWN);
        assertThat(gateway.queryPayment(ORDER).status()).isEqualTo(ObservationStatus.UNREACHABLE);
        assertThat(gateway.queryCalls()).isEqualTo(2);
    }

    @Test
    void fakeGatewayScriptsCloseOutcomes() {
        gateway.scriptClose(ALREADY_PAID, GatewayPaymentObservation.paid(ORDER, "tx-1", 12800));
        var alreadyPaid = gateway.closeOrder(ORDER);
        assertThat(alreadyPaid.outcome()).isEqualTo(ALREADY_PAID);
        assertThat(alreadyPaid.payment()).isNotNull();
        assertThat(alreadyPaid.payment().paidAmountMinor()).isEqualTo(12800L);

        gateway.scriptClose(NEEDS_QUERY);
        assertThat(gateway.closeOrder(ORDER).outcome()).isEqualTo(NEEDS_QUERY);

        gateway.setMode(GatewayMode.DOWN);
        assertThat(gateway.closeOrder(ORDER).outcome()).isEqualTo(RETRYABLE_FAILURE);
        assertThat(gateway.closeCalls()).isEqualTo(3);
    }

    @Test
    void fakeGatewayScriptsRefundAcceptanceAndQueries() {
        var command = new RefundCommand(ORDER, REFUND_ID, 4800L, "CNY");

        gateway.scriptRefund(ACCEPTED);
        var accepted = gateway.refund(command);
        assertThat(accepted.acceptance()).isEqualTo(ACCEPTED);
        assertThat(accepted.failureCode()).isNull();
        assertThat(gateway.queryRefund(REFUND_ID).status())
                .isEqualTo(GatewayRefundObservation.RefundObservationStatus.PROCESSING);

        gateway.scriptRefund(
                REFUND_ID, GatewayRefundResult.rejected("REFUND_WINDOW_ELAPSED"));
        var rejected = gateway.refund(command);
        assertThat(rejected.acceptance()).isEqualTo(NON_RETRYABLE_REJECTION);
        assertThat(rejected.failureCode()).isEqualTo("REFUND_WINDOW_ELAPSED");
        assertThat(gateway.queryRefund(REFUND_ID).status())
                .isEqualTo(GatewayRefundObservation.RefundObservationStatus.FAILED);

        gateway.scriptRefund(GatewayRefundResult.retryable("SYSTEM_BUSY"));
        assertThat(gateway.refund(new RefundCommand(ORDER, "RF-2", 100L, "CNY")).acceptance())
                .isEqualTo(GatewayRefundResult.RefundAcceptance.RETRYABLE_FAILURE);
        assertThat(gateway.queryRefund("RF-2").status())
                .isEqualTo(GatewayRefundObservation.RefundObservationStatus.NOT_FOUND);

        gateway.setMode(GatewayMode.DOWN);
        assertThat(gateway.refund(new RefundCommand(ORDER, "RF-3", 100L, "CNY")).acceptance())
                .isEqualTo(GatewayRefundResult.RefundAcceptance.RETRYABLE_FAILURE);
        assertThat(gateway.queryRefund("RF-3").status())
                .isEqualTo(GatewayRefundObservation.RefundObservationStatus.UNREACHABLE);
        assertThat(gateway.refundCalls()).isEqualTo(4);
        assertThat(gateway.refundQueryCalls()).isEqualTo(4);
    }

    @Test
    void resetClearsScriptsCountersAndMode() {
        gateway.script(ORDER, GatewayPaymentObservation.paid(ORDER, "tx-1", 12800));
        gateway.setMode(GatewayMode.DOWN);
        gateway.queryPayment(ORDER);

        gateway.reset();

        assertThat(gateway.mode()).isEqualTo(GatewayMode.UP);
        assertThat(gateway.queryCalls()).isZero();
        assertThat(gateway.queryPayment(ORDER).status()).isEqualTo(ObservationStatus.UNPAID);
    }

    @Test
    void initiatePaymentIsDeterministicIdempotentAndFailsWhenDown() {
        var command = new InitiatePaymentCommand(ORDER, 12800, "CNY");

        var first = gateway.initiatePayment(command);
        assertThat(first.outcome())
                .isEqualTo(GatewayInitiationResult.InitiationOutcome.ACCEPTED);
        assertThat(first.channelTxId()).isEqualTo("fake-tx-" + ORDER);
        assertThat(first.qrCode()).isNotBlank();
        assertThat(first.expiresAt()).isEqualTo(NOW.plusSeconds(300));

        var second = gateway.initiatePayment(command);
        assertThat(second.channelTxId()).isEqualTo(first.channelTxId());

        gateway.setMode(GatewayMode.DOWN);
        assertThat(gateway.initiatePayment(command).outcome())
                .isEqualTo(GatewayInitiationResult.InitiationOutcome.RETRYABLE);
        assertThat(gateway.initiateCalls()).isEqualTo(3);
    }

    @Test
    void refundCommandIsValidated() {
        assertThatThrownBy(() -> new RefundCommand(ORDER, REFUND_ID, 0L, "CNY"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RefundCommand(ORDER, " ", 100L, "CNY"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RefundCommand(ORDER, REFUND_ID, 100L, " "))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void p0_1_initiationCommandCarriesOptionalLineItems() throws Exception {
        // Given / When
        var components =
                java.util.Arrays.stream(InitiatePaymentCommand.class.getRecordComponents())
                        .map(java.lang.reflect.RecordComponent::getName)
                        .toList();

        // Then
        assertThat(components).contains("lineItems");
        assertThat(Class.forName("com.resilientpay.payment.gateway.GatewayLineItem"))
                .isNotNull();
    }
}
