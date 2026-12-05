package com.resilientpay.payment.web;

import com.resilientpay.payment.service.OrderQueryService;
import com.resilientpay.payment.web.dto.PosDtos.OrderResponse;
import java.util.Objects;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Tenant-isolated order read endpoint. */
@RestController
@RequestMapping("/api/v1/orders")
public class OrderQueryController {

    private final OrderQueryService queries;

    public OrderQueryController(OrderQueryService queries) {
        this.queries = Objects.requireNonNull(queries, "queries");
    }

    @GetMapping("/{orderNo}")
    public OrderResponse get(
            @PathVariable String orderNo,
            @RequestAttribute(AuthInterceptor.PRINCIPAL_ATTRIBUTE) AuthPrincipal principal) {
        principal.requireScope("order:read");
        return OrderResponse.from(queries.get(orderNo, principal));
    }
}
