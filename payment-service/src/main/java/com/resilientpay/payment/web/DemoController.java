package com.resilientpay.payment.web;

import com.resilientpay.payment.config.GatewayProperties;
import com.resilientpay.payment.domain.order.OrderSnapshot;
import com.resilientpay.payment.gateway.FakePaymentGateway;
import com.resilientpay.payment.gateway.GatewayMode;
import com.resilientpay.payment.gateway.GatewayPaymentObservation;
import com.resilientpay.payment.gateway.GatewayScenario;
import com.resilientpay.payment.persistence.entity.OrderEntity;
import com.resilientpay.payment.persistence.entity.StoreInventoryEntity;
import com.resilientpay.payment.persistence.repository.OrderRepository;
import com.resilientpay.payment.persistence.repository.StoreInventoryRepository;
import com.resilientpay.payment.service.OrderLifecycleService;
import com.resilientpay.payment.service.OrderNotFoundException;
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
import org.springframework.web.bind.annotation.RequestParam;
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
    private final OrderRepository orderRepository;
    private final StoreInventoryRepository storeInventory;
    private final Clock clock;

    public DemoController(
            OrderLifecycleService lifecycle,
            OrderQueryService queries,
            FakePaymentGateway gateway,
            GatewayProperties gatewayProperties,
            OrderRepository orderRepository,
            StoreInventoryRepository storeInventory,
            Clock clock) {
        this.lifecycle = Objects.requireNonNull(lifecycle, "lifecycle");
        this.queries = Objects.requireNonNull(queries, "queries");
        this.gateway = Objects.requireNonNull(gateway, "gateway");
        this.gatewayProperties = Objects.requireNonNull(gatewayProperties, "gatewayProperties");
        this.orderRepository = Objects.requireNonNull(orderRepository, "orderRepository");
        this.storeInventory = Objects.requireNonNull(storeInventory, "storeInventory");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    @PostMapping("/orders/{orderNo}/expire")
    public Map<String, Object> expire(@PathVariable String orderNo) {
        OrderEntity order =
                orderRepository
                        .findByOrderNo(orderNo)
                        .orElseThrow(() -> new OrderNotFoundException(orderNo));
        order.setPaymentTimeoutAt(clock.instant().minusSeconds(1));
        orderRepository.saveAndFlush(order);
        TransitionResult result = lifecycle.expire(orderNo);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("orderNo", orderNo);
        response.put("resultingStatus", result.status().name());
        return response;
    }

    @PostMapping("/inventory/{storeId}/{sku}")
    public Map<String, Object> seedInventory(
            @PathVariable String storeId,
            @PathVariable String sku,
            @RequestParam(defaultValue = "1000") int allocated,
            @RequestParam(defaultValue = "0") int posHold,
            @RequestParam(defaultValue = "0") int onlineHold,
            @RequestParam(defaultValue = "0") int safety) {
        StoreInventoryEntity pool =
                storeInventory
                        .findByStoreIdAndSku(storeId, sku)
                        .orElseGet(StoreInventoryEntity::new);
        pool.setStoreId(storeId);
        pool.setSku(sku);
        pool.setAllocatedQty(allocated);
        pool.setPosHoldQty(posHold);
        pool.setOnlineHoldQty(onlineHold);
        pool.setSafetyStock(safety);
        storeInventory.saveAndFlush(pool);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("storeId", storeId);
        response.put("sku", sku);
        response.put("allocatedQty", allocated);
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
