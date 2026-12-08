package com.resilientpay.payment.service;

import com.resilientpay.payment.domain.order.OrderSnapshot;
import com.resilientpay.payment.persistence.entity.OrderEntity;
import com.resilientpay.payment.persistence.mapper.OrderMapper;
import com.resilientpay.payment.persistence.repository.OrderRepository;
import com.resilientpay.payment.web.AuthPrincipal;
import java.util.Objects;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Reads order snapshots with tenant isolation.
 *
 * <p>A caller bound to a store or merchant can only read orders in that tenant; anything else is
 * reported as not found so the API never reveals another store's order numbers. Ops and internal
 * principals with an unbound store are allowed through.
 */
@Service
public class OrderQueryService {

    private final OrderRepository orders;
    private final OrderMapper mapper;
    private final TransactionTemplate transactions;

    public OrderQueryService(
            OrderRepository orders,
            OrderMapper mapper,
            PlatformTransactionManager transactionManager) {
        this.orders = orders;
        this.mapper = mapper;
        this.transactions = new TransactionTemplate(Objects.requireNonNull(transactionManager));
    }

    /**
     * Returns one order visible to the caller.
     *
     * @param orderNo merchant order number
     * @param principal authenticated caller, or {@code null} for internal callers
     * @return immutable order snapshot
     * @throws OrderNotFoundException when the order does not exist or is outside the tenant
     */
    public OrderSnapshot get(String orderNo, AuthPrincipal principal) {
        return Objects.requireNonNull(
                transactions.execute(
                        status -> {
                            OrderEntity order =
                                    orders.findByOrderNo(orderNo)
                                            .orElseThrow(
                                                    () -> new OrderNotFoundException(orderNo));
                            requireVisible(order, principal);
                            return mapper.toSnapshot(order);
                        }));
    }

    private static void requireVisible(OrderEntity order, AuthPrincipal principal) {
        if (principal == null) {
            return;
        }
        if (principal.merchantId() != null
                && !principal.merchantId().equals(order.getMerchantId())) {
            throw new OrderNotFoundException(order.getOrderNo());
        }
        if (principal.storeId() != null && !principal.storeId().equals(order.getStoreId())) {
            throw new OrderNotFoundException(order.getOrderNo());
        }
    }
}
