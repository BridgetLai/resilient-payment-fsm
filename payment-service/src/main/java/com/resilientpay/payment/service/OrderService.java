package com.resilientpay.payment.service;

import com.resilientpay.payment.config.GatewayProperties;
import com.resilientpay.payment.config.InventoryMode;
import com.resilientpay.payment.config.OrderTerminalProperties;
import com.resilientpay.payment.config.OrderTerminalProperties.TerminalPolicy;
import com.resilientpay.payment.domain.order.OrderLineMode;
import com.resilientpay.payment.domain.order.OrderSnapshot;
import com.resilientpay.payment.domain.order.OrderState;
import com.resilientpay.payment.domain.order.TerminalType;
import com.resilientpay.payment.gateway.GatewayCloseResult;
import com.resilientpay.payment.gateway.GatewayInitiationResult;
import com.resilientpay.payment.gateway.GatewayLineItem;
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
    private static final String ALERT_ALREADY_PAID = "PAYMENT_CODE_ALREADY_PAID";
    private static final String ALERT_CLOSE_FAILED = "PAYMENT_CODE_CLOSE_FAILED";

    private final OrderRepository orders;
    private final OrderItemRepository orderItems;
    private final OrderMapper mapper;
    private final InventoryPort inventory;
    private final OrderTerminalProperties terminalProperties;
    private final PriceCatalog catalog;
    private final PaymentGatewayClient gateway;
    private final AlertSink alerts;
    private final IdempotencyFilter idempotency;
    private final GatewayProperties gatewayProperties;
    private final Clock clock;
    private final Duration paymentTimeout;
    private final TransactionTemplate transactions;

    public OrderService(
            OrderRepository orders,
            OrderItemRepository orderItems,
            OrderMapper mapper,
            InventoryPort inventory,
            OrderTerminalProperties terminalProperties,
            PriceCatalog catalog,
            PaymentGatewayClient gateway,
            AlertSink alerts,
            IdempotencyFilter idempotency,
            GatewayProperties gatewayProperties,
            Clock clock,
            PlatformTransactionManager transactionManager,
            @Value("${payment-timeout:300s}") Duration paymentTimeout) {
        this.orders = orders;
        this.orderItems = orderItems;
        this.mapper = mapper;
        this.inventory = inventory;
        this.terminalProperties = Objects.requireNonNull(terminalProperties, "terminalProperties");
        this.catalog = catalog;
        this.gateway = gateway;
        this.alerts = Objects.requireNonNull(alerts, "alerts");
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
        GatewayProperties.ChannelConfig channel = gatewayProperties.channel(command.channel());
        String merchantId = effectiveMerchantId(command, channel);
        TerminalType terminalType = effectiveTerminalType(command);
        TerminalPolicy policy = requirePolicy(terminalType);
        OrderLineMode lineMode = effectiveLineMode(command);

        Optional<OrderEntity> active =
                activeOrderForBasket(merchantId, command.storeId(), command.basketId());
        if (active.isPresent()) {
            throw new ActivePaymentExistsException(active.get().getOrderNo());
        }

        long totalMinor = 0L;
        List<OrderItemEntity> items = new ArrayList<>();
        if (lineMode == OrderLineMode.AMOUNT_ONLY) {
            long amountMinor = command.amountMinor();
            OrderItemEntity item = new OrderItemEntity();
            item.setSku("__ORDER__");
            item.setQty(1);
            item.setUnitPriceMinor(amountMinor);
            item.setRefundableQty(0);
            item.setRefundableAmountMinor(0);
            items.add(item);
            totalMinor = amountMinor;
        } else {
            for (ItemCommand requested : command.items()) {
                long unitPriceMinor = catalog.unitPriceMinor(command.storeId(), requested.sku());
                totalMinor =
                        Math.addExact(
                                totalMinor,
                                Math.multiplyExact(unitPriceMinor, requested.qty()));

                OrderItemEntity item = new OrderItemEntity();
                item.setSku(requested.sku());
                item.setQty(requested.qty());
                item.setUnitPriceMinor(unitPriceMinor);
                item.setRefundableQty(0);
                item.setRefundableAmountMinor(0);
                items.add(item);
            }
        }

        OrderEntity order = new OrderEntity();
        order.setOrderNo(command.orderNo());
        order.setMerchantId(merchantId);
        order.setChannelMerchantId(channel.getMerchantId());
        order.setChannel(command.channel());
        order.setStoreId(command.storeId());
        order.setTerminalId(command.terminalId());
        order.setBasketId(command.basketId());
        order.setTerminalType(terminalType);
        order.setOrderLineMode(lineMode);
        order.setDescription(command.description());
        order.setCurrency(channel.getCurrency());
        order.setOrderAmountMinor(totalMinor);
        order.setStatus(OrderState.PAYING);
        order.setNeedReconcile(false);
        order.setGatewayClosed(false);
        order.setPaymentTimeoutAt(clock.instant().plus(paymentTimeout));
        items.forEach(order::addItem);
        orders.saveAndFlush(order);

        if (policy.getInventoryMode() == InventoryMode.LOCAL
                && lineMode == OrderLineMode.SKU_LINES
                && inventory.enabled()) {
            OrderSnapshot snapshot = mapper.toSnapshot(order);
            InventoryReservationResult reservation = inventory.reserve(snapshot, snapshot.items());
            if (!reservation.reserved()) {
                throw new InsufficientStoreStockException(command.orderNo());
            }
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
        List<GatewayLineItem> lineItems =
                order.getOrderLineMode() == OrderLineMode.AMOUNT_ONLY
                        ? List.of()
                        : loadSnapshot(orderNo).items().stream()
                                .map(
                                        item ->
                                                new GatewayLineItem(
                                                        item.sku(),
                                                        null,
                                                        item.qty(),
                                                        item.unitPriceMinor()))
                                .toList();
        GatewayInitiationResult result =
                gateway.initiatePayment(
                        new InitiatePaymentCommand(
                                orderNo,
                                order.getOrderAmountMinor(),
                                order.getCurrency(),
                                lineItems));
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

        if (!hasCode) {
            // Submission is idempotent per order number, so two concurrent retries can both obtain
            // the same code. The conditional write lets the first writer win without an optimistic
            // locking failure; the loser reads the committed value on reload. The status predicate
            // stops a cancel or force close that committed during the gateway call.
            Integer attached =
                    transactions.execute(
                            status -> orders.casChannelTxId(order.getId(), result.channelTxId()));
            OrderEntity fresh = requireOrder(orderNo);
            if (attached == null || attached == 0) {
                if (fresh.getStatus() == OrderState.PAYING && fresh.getChannelTxId() != null) {
                    // Another submission won the attach; the gateway returned the same code.
                    return new OrderCreationResult(
                            loadSnapshot(orderNo), duplicate, result.qrCode(), result.expiresAt());
                }
                if (fresh.getStatus() == OrderState.PAYING) {
                    throw new OrderCreationInProgressException(orderNo);
                }
                closeGatewayIfUnpaid(fresh);
                return new OrderCreationResult(loadSnapshot(orderNo), duplicate, null, null);
            }
            return new OrderCreationResult(
                    loadSnapshot(orderNo), duplicate, result.qrCode(), result.expiresAt());
        }

        // The order already had a code before the gateway call. Re-read it afterwards because a
        // cancel or force close may have committed while the call was in flight.
        OrderEntity fresh = requireOrder(orderNo);
        if (fresh.getStatus() != OrderState.PAYING) {
            closeGatewayIfUnpaid(fresh);
            return new OrderCreationResult(loadSnapshot(orderNo), duplicate, null, null);
        }
        return new OrderCreationResult(
                loadSnapshot(orderNo), duplicate, result.qrCode(), result.expiresAt());
    }

    private OrderEntity requireOrder(String orderNo) {
        return orders.findByOrderNo(orderNo)
                .orElseThrow(() -> new OrderNotFoundException(orderNo));
    }

    /**
     * Closes the gateway transaction when the order left {@code PAYING} unpaid during submission.
     *
     * <p>A captured payment is never closed; the callback and reconciliation paths own that state.
     * An ambiguous close or an already-paid response raises a P1 alert so operations can follow up
     * without reopening the terminal lifecycle.
     */
    private void closeGatewayIfUnpaid(OrderEntity order) {
        if (!isTerminalUnpaid(order.getStatus())) {
            return;
        }
        GatewayCloseResult close = gateway.closeOrder(order.getOrderNo());
        if (close.outcome() == GatewayCloseResult.CloseOutcome.ALREADY_PAID) {
            alerts.raise(
                    ALERT_ALREADY_PAID,
                    Map.of("orderNo", order.getOrderNo(), "status", order.getStatus().name()));
        } else if (close.outcome() != GatewayCloseResult.CloseOutcome.CLOSED) {
            alerts.raise(
                    ALERT_CLOSE_FAILED,
                    Map.of(
                            "orderNo", order.getOrderNo(),
                            "status", order.getStatus().name(),
                            "closeOutcome", close.outcome().name()));
        }
    }

    private static boolean isTerminalUnpaid(OrderState status) {
        return status == OrderState.CLOSED
                || status == OrderState.EXPIRED
                || status == OrderState.FORCE_CLOSED
                || status == OrderState.PAY_FAILED;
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

    private Optional<OrderEntity> activeOrderForBasket(
            String merchantId, String storeId, String basketId) {
        if (basketId == null || storeId == null) {
            return Optional.empty();
        }
        return orders.findByMerchantIdAndStoreIdAndBasketId(merchantId, storeId, basketId).stream()
                .filter(
                        order ->
                                order.getStatus() == OrderState.PAYING
                                        || order.getStatus() == OrderState.AMOUNT_MISMATCH)
                .findFirst();
    }

    private TerminalType effectiveTerminalType(OrderCommand command) {
        return command.terminalType() == null
                ? terminalProperties.getDefaultTerminalType()
                : command.terminalType();
    }

    private TerminalPolicy requirePolicy(TerminalType terminalType) {
        TerminalPolicy policy = terminalProperties.policyFor(terminalType);
        if (policy == null) {
            throw new InvalidOrderException("No terminal policy configured for " + terminalType);
        }
        return policy;
    }

    private OrderLineMode effectiveLineMode(OrderCommand command) {
        if (command.orderLineMode() != null) {
            return command.orderLineMode();
        }
        return command.amountMinor() != null && command.items().isEmpty()
                ? OrderLineMode.AMOUNT_ONLY
                : OrderLineMode.SKU_LINES;
    }

    private String effectiveMerchantId(
            OrderCommand command, GatewayProperties.ChannelConfig channel) {
        return command.merchantId() != null && !command.merchantId().isBlank()
                ? command.merchantId()
                : channel.getMerchantId();
    }

    private void assertSameContent(OrderEntity existing, OrderCommand command) {
        TerminalType terminalType = effectiveTerminalType(command);
        OrderLineMode lineMode = effectiveLineMode(command);
        boolean sameHeader =
                Objects.equals(existing.getStoreId(), command.storeId())
                        && Objects.equals(existing.getTerminalId(), command.terminalId())
                        && Objects.equals(existing.getBasketId(), command.basketId())
                        && Objects.equals(existing.getCurrency(), command.currency())
                        && Objects.equals(existing.getChannel(), command.channel())
                        && existing.getTerminalType() == terminalType
                        && existing.getOrderLineMode() == lineMode;
        boolean sameLines =
                lineMode == OrderLineMode.AMOUNT_ONLY
                        ? existing.getOrderAmountMinor() == command.amountMinor()
                                && Objects.equals(existing.getDescription(), command.description())
                        : sameItems(existing.getId(), command.items());
        if (!sameHeader || !sameLines) {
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
        GatewayProperties.ChannelConfig channel = gatewayProperties.channel(command.channel());
        String merchantId = effectiveMerchantId(command, channel);
        return activeOrderForBasket(merchantId, command.storeId(), command.basketId())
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
        GatewayProperties.ChannelConfig channel = gatewayProperties.channel(command.channel());
        TerminalType terminalType = effectiveTerminalType(command);
        TerminalPolicy policy = requirePolicy(terminalType);
        OrderLineMode lineMode = effectiveLineMode(command);
        if (!policy.getAllowedLineModes().contains(lineMode)) {
            throw new InvalidOrderException(
                    "Line mode " + lineMode + " is not allowed for " + terminalType);
        }

        boolean hasItems = !command.items().isEmpty();
        boolean hasAmount = command.amountMinor() != null;
        if (hasItems == hasAmount) {
            throw new InvalidOrderException(
                    "Exactly one of items or amountMinor must be present");
        }
        if (lineMode == OrderLineMode.SKU_LINES) {
            if (!hasItems) {
                throw new InvalidOrderException("SKU_LINES requires items");
            }
            if (command.items().size() > MAX_ITEMS) {
                throw new InvalidOrderException(
                        "An order may contain at most " + MAX_ITEMS + " items");
            }
            for (ItemCommand item : command.items()) {
                if (item.sku() == null || item.sku().length() > 64) {
                    throw new InvalidOrderException("sku must be 1-64 characters");
                }
            }
        } else {
            if (!hasAmount) {
                throw new InvalidOrderException("AMOUNT_ONLY requires amountMinor");
            }
            if (command.amountMinor() <= 0) {
                throw new InvalidOrderException("amountMinor must be positive");
            }
            if (command.description() != null && command.description().length() > 255) {
                throw new InvalidOrderException("description must be at most 255 characters");
            }
        }
        if (command.description() != null && command.description().length() > 255) {
            throw new InvalidOrderException("description must be at most 255 characters");
        }
        if (policy.isRequireStore()) {
            requireText(command.storeId(), "storeId");
        } else if (command.storeId() != null && command.storeId().length() > 64) {
            throw new InvalidOrderException("storeId must be at most 64 characters");
        }
        if (policy.isRequireTerminal()) {
            requireText(command.terminalId(), "terminalId");
        } else if (command.terminalId() != null && command.terminalId().length() > 64) {
            throw new InvalidOrderException("terminalId must be at most 64 characters");
        }
        if (policy.isRequireBasket()) {
            requireText(command.basketId(), "basketId");
        } else if (command.basketId() != null && command.basketId().length() > 64) {
            throw new InvalidOrderException("basketId must be at most 64 characters");
        }
        if (command.currency() == null || command.currency().length() != 3) {
            throw new InvalidOrderException("currency must be a three-letter ISO code");
        }
        if (!command.currency().equals(channel.getCurrency())) {
            throw new InvalidOrderException(
                    "Unsupported currency " + command.currency());
        }
    }

    private static void requireText(String value, String field) {
        if (value == null || value.isBlank() || value.length() > 64) {
            throw new InvalidOrderException(field + " must be 1-64 characters");
        }
    }
}
