package com.resilientpay.payment.web;

import com.resilientpay.payment.config.GatewayProperties;
import com.resilientpay.payment.domain.order.OrderSnapshot;
import com.resilientpay.payment.gateway.FakePaymentGateway;
import com.resilientpay.payment.gateway.GatewayMode;
import com.resilientpay.payment.gateway.GatewayPaymentObservation;
import com.resilientpay.payment.gateway.GatewayScenario;
import com.resilientpay.payment.service.OrderLifecycleService;
import com.resilientpay.payment.service.OrderQueryService;
import com.resilientpay.payment.service.TransitionResult;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Demo-only simulation endpoints for end-to-end runs. */
@RestController
@Profile("demo")
@RequestMapping("/api/v1/internal/demo")
public class DemoController {

    private final OrderLifecycleService lifecycle;
    private final OrderQueryService queries;
    private final FakePaymentGateway gateway;
    private final GatewayProperties gatewayProperties;
    private final Clock clock;

    public DemoController(
            OrderLifecycleService lifecycle,
            OrderQueryService queries,
            FakePaymentGateway gateway,
            GatewayProperties gatewayProperties,
            Clock clock) {
        this.lifecycle = Objects.requireNonNull(lifecycle, "lifecycle");
        this.queries = Objects.requireNonNull(queries, "queries");
        this.gateway = Objects.requireNonNull(gateway, "gateway");
        this.gatewayProperties = Objects.requireNonNull(gatewayProperties, "gatewayProperties");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    @PostMapping("/orders/{orderNo}/expire")
    public Map<String, Object> expire(@PathVariable String orderNo) {
        TransitionResult result = lifecycle.expire(orderNo);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("orderNo", orderNo);
        response.put("resultingStatus", result.status().name());
        return response;
    }

    @PostMapping("/orders/{orderNo}/pay")
    public Map<String, Object> pay(@PathVariable String orderNo) {
        OrderSnapshot order = queries.get(orderNo, null);
        String channelTxId =
                order.channelTxId() == null ? "demo-tx-" + orderNo : order.channelTxId();
        gateway.script(
                orderNo,
                GatewayPaymentObservation.paid(
                        orderNo,
                        channelTxId,
                        order.orderAmountMinor(),
                        gatewayProperties.getMerchantId(),
                        order.currency(),
                        clock.instant()));
        return scripted(orderNo, "PAID");
    }

    @PostMapping("/orders/{orderNo}/fail")
    public Map<String, Object> fail(@PathVariable String orderNo) {
        queries.get(orderNo, null);
        gateway.script(GatewayScenario.PAY_FAILED, orderNo);
        return scripted(orderNo, "PAY_FAILED");
    }

    @PostMapping("/gateway/{mode}")
    public Map<String, Object> gatewayMode(@PathVariable String mode) {
        GatewayMode resolved = GatewayMode.valueOf(mode.toUpperCase(Locale.ROOT));
        gateway.setMode(resolved);
        return Map.of("mode", resolved.name());
    }

    private static Map<String, Object> scripted(String orderNo, String outcome) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("orderNo", orderNo);
        response.put("scripted", outcome);
        return response;
    }
}
