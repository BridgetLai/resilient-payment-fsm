package com.resilientpay.payment.service;

import com.resilientpay.payment.config.GatewayProperties;
import com.resilientpay.payment.domain.order.OrderSnapshot;
import com.resilientpay.payment.domain.order.OrderState;
import com.resilientpay.payment.gateway.GatewayInitiationResult;
import com.resilientpay.payment.gateway.InitiatePaymentCommand;
import com.resilientpay.payment.gateway.PaymentGatewayClient;
import com.resilientpay.payment.persistence.entity.OrderEntity;
import com.resilientpay.payment.persistence.entity.OrderItemEntity;
import com.resilientpay.payment.persistence.mapper.OrderMapper;
import com.resilientpay.payment.persistence.repository.OrderItemRepository;
import com.resilientpay.payment.persistence.repository.OrderRepository;
import com.resilientpay.payment.redis.IdempotencyFilter;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Creates POS orders in {@code PAYING}, reserves the local store pool, and obtains the payment code.
 *
 * <p>Order insertion and reservation run in one local transaction. The gateway submission runs
 * after that transaction commits, so a gateway outage leaves a retryable {@code PAYING} order with
 * its reservation intact; repeating the same creation request retries the payment-code step. A
 * duplicate order number returns the existing order, and the active-basket guard rejects a second
 * order while the basket has one in {@code PAYING} or {@code AMOUNT_MISMATCH}.
 *
 * <p>Token binding (merchant, store, and terminal) is enforced by the web layer before this
 * service is called. The merchant identity is server configuration, and item prices come from
 * {@link PriceCatalog}; clients never supply either.
 */
@Service
public class OrderService {

    private static final Pattern ORDER_NO = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private static final int MAX_ITEMS = 100;
    private static final Duration IDEMPOTENCY_TTL = Duration.ofSeconds(300);

    private final OrderRepository orders;
    private final OrderItemRepository orderItems;
    private final OrderMapper mapper;
    private final InventoryService inventory;
    private final PriceCatalog catalog;
    private final PaymentGatewayClient gateway;
    private final IdempotencyFilter idempotency;
    private final GatewayProperties gatewayProperties;
    private final Clock clock;
    private final Duration paymentTimeout;
    private final TransactionTemplate transactions;

    public OrderService(
            OrderRepository orders,
            OrderItemRepository orderItems,
            OrderMapper mapper,
            InventoryService inventory,
            PriceCatalog catalog,
            PaymentGatewayClient gateway,
            IdempotencyFilter idempotency,
            GatewayProperties gatewayProperties,
            Clock clock,
            PlatformTransactionManager transactionManager,
            @Value("${payment-timeout:300s}") Duration paymentTimeout) {
        this.orders = orders;
        this.orderItems = orderItems;
        this.mapper = mapper;
        this.inventory = inventory;
        this.catalog = catalog;
        this.gateway = gateway;
        this.idempotency = idempotency;
        this.gatewayProperties = gatewayProperties;
        this.clock = clock;
        this.transactions = new TransactionTemplate(Objects.requireNonNull(transactionManager));
        this.paymentTimeout = paymentTimeout;
    }

    /**
     * Creates an order, or returns the existing order for a repeated order number.
     *
     * @param command order request
     * @return the persisted order snapshot, including the payment channel transaction id
     * @throws InvalidOrderException when the request is malformed
     * @throws ActivePaymentExistsException when the basket already has an active payment
     * @throws DuplicateOrderException when the order number exists with different content
     * @throws InsufficientStoreStockException when the local pool cannot cover the sale
     * @throws GatewayUnavailableException when the payment code could not be obtained
     */
    public OrderSnapshot create(OrderCommand command) {
        return createWithDetails(command).order();
    }

    /**
     * Creates an order and returns the payment code details required by the POS response.
     *
     * @param command order request
     * @return order snapshot, duplicate flag, and payment code details
     * @throws InvalidOrderException when the request is malformed
     * @throws ActivePaymentExistsException when the basket already has an active payment
     * @throws DuplicateOrderException when the order number exists with different content
     * @throws InsufficientStoreStockException when the local pool cannot cover the sale
     * @throws GatewayUnavailableException when the payment code could not be obtained
     */
    public OrderCreationResult createWithDetails(OrderCommand command) {
        validate(command);

        Optional<OrderEntity> existing = orders.findByOrderNo(command.orderNo());
        if (existing.isPresent()) {
            assertSameContent(existing.get(), command);
            return paymentDetails(existing.get(), true);
        }

        if (!idempotency.tryAcquire(command.orderNo(), IDEMPOTENCY_TTL)) {
            return orders.findByOrderNo(command.orderNo())
                    .map(
                            found -> {
                                assertSameContent(found, command);
                                return paymentDetails(found, true);
                            })
                    .orElseThrow(
                            () -> new OrderCreationInProgressException(command.orderNo()));
        }

        try {
            transactions.executeWithoutResult(status -> insertAndReserve(command));
            OrderEntity created =
                    orders.findByOrderNo(command.orderNo())
                            .orElseThrow(() -> new OrderNotFoundException(command.orderNo()));
            return paymentDetails(created, false);
        } catch (DataIntegrityViolationException conflict) {
            idempotency.release(command.orderNo());
            throw translateConstraint(conflict, command);
        } catch (RuntimeException failure) {
            idempotency.release(command.orderNo());
            throw failure;
        }
    }

    private void insertAndReserve(OrderCommand command) {
        Optional<OrderEntity> active = activeOrderForBasket(command.basketId());
        if (active.isPresent()) {
            throw new ActivePaymentExistsException(active.get().getOrderNo());
        }

        long totalMinor = 0L;
        List<OrderItemEntity> items = new ArrayList<>(command.items().size());
        for (ItemCommand requested : command.items()) {
            long unitPriceMinor = catalog.unitPriceMinor(command.storeId(), requested.sku());
            totalMinor =
                    Math.addExact(
                            totalMinor, Math.multiplyExact(unitPriceMinor, requested.qty()));

            OrderItemEntity item = new OrderItemEntity();
            item.setSku(requested.sku());
            item.setQty(requested.qty());
            item.setUnitPriceMinor(unitPriceMinor);
            item.setRefundableQty(0);
            item.setRefundableAmountMinor(0);
            items.add(item);
        }

        GatewayProperties.ChannelConfig channel = gatewayProperties.channel(command.channel());
        OrderEntity order = new OrderEntity();
        order.setOrderNo(command.orderNo());
        order.setMerchantId(channel.getMerchantId());
        order.setChannel(command.channel());
        order.setStoreId(command.storeId());
        order.setTerminalId(command.terminalId());
        order.setBasketId(command.basketId());
        order.setCurrency(channel.getCurrency());
        order.setOrderAmountMinor(totalMinor);
        order.setStatus(OrderState.PAYING);
        order.setNeedReconcile(false);
        order.setGatewayClosed(false);
        order.setPaymentTimeoutAt(clock.instant().plus(paymentTimeout));
        items.forEach(order::addItem);
        orders.saveAndFlush(order);

        OrderSnapshot snapshot = mapper.toSnapshot(order);
        InventoryService.ReservationResult reservation =
                inventory.reserve(snapshot, snapshot.items());
        if (!reservation.reserved()) {
            throw new InsufficientStoreStockException(command.orderNo());
        }
    }

    private OrderCreationResult paymentDetails(OrderEntity order, boolean duplicate) {
        String orderNo = order.getOrderNo();
        // A retry only exists to finish the payment-code step of a live, unpaid order. Attaching
        // a fresh code to a failed, expired, or closed order would reopen a terminal lifecycle.
        if (order.getStatus() != OrderState.PAYING) {
            return new OrderCreationResult(loadSnapshot(orderNo), duplicate, null, null);
        }

        boolean hasCode = order.getChannelTxId() != null;
        GatewayInitiationResult result =
                gateway.initiatePayment(
                        new InitiatePaymentCommand(
                                orderNo, order.getOrderAmountMinor(), order.getCurrency()));
        if (result.outcome() != GatewayInitiationResult.InitiationOutcome.ACCEPTED) {
            if (hasCode) {
                // The order already has a payment code. A duplicate response is still useful even
                // when the gateway cannot re-issue the QR text right now.
                return new OrderCreationResult(loadSnapshot(orderNo), duplicate, null, null);
            }
            throw new GatewayUnavailableException(
                    "Payment initiation for order "
                            + orderNo
                            + " failed: "
                            + result.failureCode());
        }

        // Submission is idempotent per order number, so two concurrent retries can both obtain
        // the same code. The conditional write lets the first writer win without an optimistic
        // locking failure; the loser reads the committed value on reload.
        if (!hasCode) {
            transactions.executeWithoutResult(
                    status -> orders.casChannelTxId(order.getId(), result.channelTxId()));
        }
        return new OrderCreationResult(
                loadSnapshot(orderNo), duplicate, result.qrCode(), result.expiresAt());
    }

    private OrderSnapshot loadSnapshot(String orderNo) {
        return Objects.requireNonNull(
                transactions.execute(
                        status ->
                                mapper.toSnapshot(
                                        orders.findByOrderNo(orderNo)
                                                .orElseThrow(
                                                        () -> new OrderNotFoundException(orderNo)))));
    }

    private Optional<OrderEntity> activeOrderForBasket(String basketId) {
        return orders.findByBasketId(basketId).stream()
                .filter(
                        order ->
                                order.getStatus() == OrderState.PAYING
                                        || order.getStatus() == OrderState.AMOUNT_MISMATCH)
                .findFirst();
    }

    private void assertSameContent(OrderEntity existing, OrderCommand command) {
        boolean sameHeader =
                Objects.equals(existing.getStoreId(), command.storeId())
                        && Objects.equals(existing.getTerminalId(), command.terminalId())
                        && Objects.equals(existing.getBasketId(), command.basketId())
                        && Objects.equals(existing.getCurrency(), command.currency())
                        && Objects.equals(existing.getChannel(), command.channel());
        if (!sameHeader || !sameItems(existing.getId(), command.items())) {
            throw new DuplicateOrderException(command.orderNo());
        }
    }

    private boolean sameItems(long orderId, List<ItemCommand> requested) {
        List<OrderItemEntity> stored = orderItems.findByOrderId(orderId);
        if (stored.size() != requested.size()) {
            return false;
        }
        Map<String, Integer> storedQuantities = new TreeMap<>();
        for (OrderItemEntity item : stored) {
            storedQuantities.merge(item.getSku(), item.getQty(), Integer::sum);
        }
        Map<String, Integer> requestedQuantities = new TreeMap<>();
        for (ItemCommand item : requested) {
            requestedQuantities.merge(item.sku(), item.qty(), Integer::sum);
        }
        return storedQuantities.equals(requestedQuantities);
    }

    private RuntimeException translateConstraint(
            DataIntegrityViolationException conflict, OrderCommand command) {
        if (orders.findByOrderNo(command.orderNo()).isPresent()) {
            return new DuplicateOrderException(command.orderNo());
        }
        return activeOrderForBasket(command.basketId())
                .<RuntimeException>map(
                        order -> new ActivePaymentExistsException(order.getOrderNo()))
                .orElse(conflict);
    }

    private void validate(OrderCommand command) {
        if (command == null) {
            throw new InvalidOrderException("command must not be null");
        }
        if (command.orderNo() == null || !ORDER_NO.matcher(command.orderNo()).matches()) {
            throw new InvalidOrderException(
                    "orderNo must match [A-Za-z0-9_-]{1,64}");
        }
        requireText(command.storeId(), "storeId");
        requireText(command.terminalId(), "terminalId");
        requireText(command.basketId(), "basketId");
        if (command.currency() == null || command.currency().length() != 3) {
            throw new InvalidOrderException("currency must be a three-letter ISO code");
        }
        if (!command.currency().equals(gatewayProperties.channel(command.channel()).getCurrency())) {
            throw new InvalidOrderException(
                    "Unsupported currency " + command.currency());
        }
        if (command.items().isEmpty()) {
            throw new InvalidOrderException("An order must contain at least one item");
        }
        if (command.items().size() > MAX_ITEMS) {
            throw new InvalidOrderException(
                    "An order may contain at most " + MAX_ITEMS + " items");
        }
        for (ItemCommand item : command.items()) {
            if (item.sku().length() > 64) {
                throw new InvalidOrderException("sku must be 1-64 characters");
            }
        }
    }

    private static void requireText(String value, String field) {
        if (value == null || value.isBlank() || value.length() > 64) {
            throw new InvalidOrderException(field + " must be 1-64 characters");
        }
    }
}
