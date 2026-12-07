package com.resilientpay.payment.channel.jdpay;

import com.resilientpay.payment.domain.refund.RefundFailureKind;
import com.resilientpay.payment.gateway.GatewayCloseResult.CloseOutcome;
import com.resilientpay.payment.gateway.GatewayRefundResult.RefundAcceptance;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * Maps the documented JD Pay business response codes to normalized gateway results.
 *
 * <p>Coverage is intentionally limited to the code groups documented in
 * {@code docs/superpowers/specs/2026-12-02-resilient-payment-fsm-design.md} and the implementation
 * plan. This class does not claim general vendor coverage and must be extended deliberately when
 * the provider publishes more codes.
 *
 * <p>Unknown close codes map to {@link CloseOutcome#NEEDS_QUERY} so the caller verifies the real
 * payment state instead of assuming a close succeeded. Unknown refund codes map to
 * {@link RefundAcceptance#NON_RETRYABLE_REJECTION} so an unrecognised provider response is
 * escalated to manual resolution instead of being retried indefinitely.
 */
public final class JdPayCodeMapper {

    /** General success code. */
    private static final String SUCCESS = "0000";

    /** Codes reporting an already expired or cancelled transaction. */
    private static final Set<String> EXPIRED_OR_CANCELLED =
            Set.of("JMPT100005", "JMPT100007", "CASH000039");

    /** Codes reporting an already paid transaction; the processor must query for the amount. */
    private static final Set<String> ALREADY_PAID = Set.of("JMPT100006", "JMPT300023");

    /** Timeout and ambiguous codes that require a status query before any decision. */
    private static final Set<String> NEEDS_QUERY =
            Set.of("00001", "JMPT100016", "99999", "00007", "00019", "00052", "99998");

    /**
     * Signature, parameter, merchant-configuration, and definitive customer-action errors that
     * retrying cannot fix. {@code 00005} means no payment method is available and the customer
     * must bind a card again.
     */
    private static final Set<String> NON_RETRYABLE =
            Set.of("00002", "00003", "00004", "00005", "00008");

    /** System, network, and request-frequency errors that may succeed on retry. */
    private static final Set<String> RETRYABLE = Set.of("00006");

    private static final Map<String, CloseOutcome> CLOSE_CODES = closeCodes();

    private JdPayCodeMapper() {}

    /**
     * Maps a JD Pay close-order business code to a normalized close outcome.
     *
     * @param code provider business code, may be {@code null} or blank
     * @param message provider message, retained for diagnostics; not used to infer the outcome
     * @return the normalized close outcome, defaulting to {@link CloseOutcome#NEEDS_QUERY}
     */
    public static CloseOutcome mapCloseCode(String code, String message) {
        return CLOSE_CODES.getOrDefault(normalize(code), CloseOutcome.NEEDS_QUERY);
    }

    /**
     * Maps a JD Pay refund business code to a normalized refund acceptance.
     *
     * @param code provider business code, may be {@code null} or blank
     * @param message provider message, retained for diagnostics; not used to infer the outcome
     * @return the normalized refund acceptance, defaulting to
     *     {@link RefundAcceptance#NON_RETRYABLE_REJECTION}
     */
    public static RefundAcceptance mapRefundCode(String code, String message) {
        String normalized = normalize(code);
        if (SUCCESS.equals(normalized)) {
            return RefundAcceptance.ACCEPTED;
        }
        if (NON_RETRYABLE.contains(normalized) || EXPIRED_OR_CANCELLED.contains(normalized)) {
            return RefundAcceptance.NON_RETRYABLE_REJECTION;
        }
        if (RETRYABLE.contains(normalized) || NEEDS_QUERY.contains(normalized)) {
            return RefundAcceptance.RETRYABLE_FAILURE;
        }
        return RefundAcceptance.NON_RETRYABLE_REJECTION;
    }

    /**
     * Maps a JD Pay refund failure code to the normalized retry classification.
     *
     * @param code provider business code
     * @param message provider message, retained for diagnostics
     * @return retryable or non-retryable classification
     */
    public static RefundFailureKind mapRefundFailureKind(String code, String message) {
        return mapRefundCode(code, message) == RefundAcceptance.NON_RETRYABLE_REJECTION
                ? RefundFailureKind.NON_RETRYABLE
                : RefundFailureKind.RETRYABLE;
    }

    private static Map<String, CloseOutcome> closeCodes() {
        Map<String, CloseOutcome> codes = new HashMap<>();
        codes.put(SUCCESS, CloseOutcome.CLOSED);
        EXPIRED_OR_CANCELLED.forEach(code -> codes.put(code, CloseOutcome.CLOSED));
        ALREADY_PAID.forEach(code -> codes.put(code, CloseOutcome.ALREADY_PAID));
        NEEDS_QUERY.forEach(code -> codes.put(code, CloseOutcome.NEEDS_QUERY));
        NON_RETRYABLE.forEach(code -> codes.put(code, CloseOutcome.NON_RETRYABLE_FAILURE));
        RETRYABLE.forEach(code -> codes.put(code, CloseOutcome.RETRYABLE_FAILURE));
        return Map.copyOf(codes);
    }

    private static String normalize(String code) {
        return code == null ? "" : code.trim();
    }
}
