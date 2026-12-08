package com.resilientpay.payment.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.resilientpay.payment.config.InventoryProperties;
import com.resilientpay.payment.domain.order.OrderItemSnapshot;
import com.resilientpay.payment.domain.order.OrderSnapshot;
import com.resilientpay.payment.persistence.entity.AuditLogEntity;
import com.resilientpay.payment.persistence.entity.InventoryCommandEntity;
import com.resilientpay.payment.persistence.entity.InventoryReservationEntity;
import com.resilientpay.payment.persistence.entity.StoreInventoryEntity;
import com.resilientpay.payment.persistence.repository.AuditLogRepository;
import com.resilientpay.payment.persistence.repository.InventoryCommandRepository;
import com.resilientpay.payment.persistence.repository.InventoryReservationRepository;
import com.resilientpay.payment.persistence.repository.OrderItemRepository;
import com.resilientpay.payment.persistence.repository.OrderRepository;
import com.resilientpay.payment.persistence.repository.StoreInventoryRepository;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Reserves, consumes, and releases the local store inventory pool for POS orders.
 *
 * <p>All writes happen in the caller's transaction and depend only on the local database, so the
 * central inventory service is never on the checkout hot path. The default conflict policy is
 * {@code PHYSICAL_PRIORITY}: when the only reason the sale cannot be covered is units promised to
 * online orders, the sale proceeds, the online shortfall is recorded on the reservation, and an
 * {@code ONLINE_ALLOCATION_SHORTFALL} audit event is written for downstream re-sourcing. A
 * shortfall caused by another POS hold or an exhausted allocation rejects the sale.
 *
 * <p>Every state change also appends an inventory command ({@code RESERVE}, {@code CONSUME},
 * {@code RELEASE}) with the idempotency key {@code action:orderId:itemId} for asynchronous
 * propagation to the central inventory system.
 */
@Service
public class InventoryService {

    /** Reservation status for an active POS hold. */
    public static final String STATUS_RESERVED = "RESERVED";

    /** Reservation status once the sale is captured. */
    public static final String STATUS_CONSUMED = "CONSUMED";

    /** Reservation status once the hold is given back. */
    public static final String STATUS_RELEASED = "RELEASED";

    /** Inventory command for a new hold. */
    public static final String ACTION_RESERVE = "RESERVE";

    /** Inventory command for a captured sale. */
    public static final String ACTION_CONSUME = "CONSUME";

    /** Inventory command for a released hold. */
    public static final String ACTION_RELEASE = "RELEASE";

    /** Audit event recording units taken from the online allocation. */
    public static final String EVENT_ONLINE_ALLOCATION_SHORTFALL = "ONLINE_ALLOCATION_SHORTFALL";

    /** Aggregate type under which store-level inventory events are recorded. */
    public static final String STORE_AGGREGATE_TYPE = "STORE";

    /** Pending inventory command delivery status. */
    public static final String COMMAND_PENDING = "PENDING";

    private final StoreInventoryRepository storeInventory;
    private final InventoryReservationRepository reservations;
    private final InventoryCommandRepository commands;
    private final OrderRepository orders;
    private final OrderItemRepository orderItems;
    private final AuditLogRepository audits;
    private final InventoryProperties properties;
    private final Clock clock;
    private final ObjectMapper objectMapper;

    public InventoryService(
            StoreInventoryRepository storeInventory,
            InventoryReservationRepository reservations,
            InventoryCommandRepository commands,
            OrderRepository orders,
            OrderItemRepository orderItems,
            AuditLogRepository audits,
            InventoryProperties properties,
            Clock clock,
            ObjectMapper objectMapper) {
        this.storeInventory = storeInventory;
        this.reservations = reservations;
        this.commands = commands;
        this.orders = orders;
        this.orderItems = orderItems;
        this.audits = audits;
        this.properties = properties;
        this.clock = clock;
        this.objectMapper = objectMapper;
    }

    /**
     * Result of a reservation attempt.
     *
     * @param reserved whether the whole order was held
     * @param shortfallQty total units taken from online-held stock
     * @param reservationIds persisted reservation identifiers in item order
     */
    public record ReservationResult(
            boolean reserved, int shortfallQty, List<Long> reservationIds) {

        public ReservationResult {
            reservationIds = List.copyOf(reservationIds);
        }
    }

    /**
     * Takes a local store-pool hold for every item and records the reservation.
     *
     * <p>The holds are acquired first. If any item cannot be covered, all holds taken by this call
     * are released and the method returns {@code reserved=false}, so a caller that chooses not to
     * abort its transaction still leaves the pool consistent.
     *
     * @param order order being paid; its store and order number identify the pool and shortfall
     * @param items order items to reserve, each with a persisted item identifier
     * @return reservation outcome; {@code reserved=false} means insufficient store stock
     */
    @Transactional
    public ReservationResult reserve(OrderSnapshot order, List<OrderItemSnapshot> items) {
        List<Hold> holds = new ArrayList<>(items.size());
        for (OrderItemSnapshot item : items) {
            Hold hold = acquire(order.storeId(), item.sku(), item.qty());
            if (hold == null) {
                releaseHolds(holds);
                return new ReservationResult(false, 0, List.of());
            }
            holds.add(hold);
        }

        List<Long> reservationIds = new ArrayList<>(items.size());
        int totalShortfall = 0;
        for (int i = 0; i < items.size(); i++) {
            OrderItemSnapshot item = items.get(i);
            Hold hold = holds.get(i);

            InventoryReservationEntity reservation = new InventoryReservationEntity();
            reservation.setOrder(orders.getReferenceById(order.id()));
            reservation.setItem(orderItems.getReferenceById(item.id()));
            reservation.setSku(item.sku());
            reservation.setQuantity(item.qty());
            reservation.setStatus(STATUS_RESERVED);
            reservation.setShortfallQty(hold.shortfallQty());
            reservation = reservations.save(reservation);
            reservationIds.add(reservation.getId());

            writeCommand(order.id(), item.id(), ACTION_RESERVE);
            totalShortfall += hold.shortfallQty();
            if (hold.shortfallQty() > 0) {
                recordShortfall(order, item, hold.shortfallQty());
            }
        }
        return new ReservationResult(true, totalShortfall, reservationIds);
    }

    /**
     * Converts every open reservation of the order into a completed sale.
     *
     * <p>The store allocation and POS hold are both reduced by the reserved quantity. The
     * operation is idempotent: a reservation already transitioned by another caller is skipped.
     *
     * @param orderId order whose reservations should be consumed
     */
    @Transactional
    public void consume(long orderId) {
        transition(orderId, true);
    }

    /**
     * Gives every open reservation of the order back to the store pool.
     *
     * <p>The POS hold is removed and the allocation is left unchanged. The operation is
     * idempotent, so a repeated release after a terminal transition is a no-op.
     *
     * @param orderId order whose reservations should be released
     */
    @Transactional
    public void release(long orderId) {
        transition(orderId, false);
    }

    /**
     * Reports whether the order still holds any reserved inventory.
     *
     * @param orderId order identifier
     * @return {@code true} when at least one reservation is still {@code RESERVED}
     */
    @Transactional(readOnly = true)
    public boolean hasOpenReservations(long orderId) {
        return reservations.existsByOrderIdAndStatus(orderId, STATUS_RESERVED);
    }

    /**
     * Acquires one item hold, returning {@code null} when the store pool cannot cover it.
     *
     * <p>A normal reservation uses the online-aware availability predicate. On a zero-row result
     * the pool is re-read once so a concurrent release is not misread as a shortfall. Under
     * {@code PHYSICAL_PRIORITY}, a hold that only conflicts with online-promised units is taken
     * with the physical-allocation predicate and the consumed online quantity is reported.
     */
    private Hold acquire(String storeId, String sku, int qty) {
        if (qty <= 0) {
            return new Hold(storeId, sku, 0, 0);
        }
        if (storeInventory.casReserve(storeId, sku, qty) == 1) {
            return new Hold(storeId, sku, qty, 0);
        }

        StoreInventoryEntity pool = storeInventory.findByStoreIdAndSku(storeId, sku).orElse(null);
        if (pool == null) {
            return null;
        }
        int available = available(pool);
        if (available >= qty) {
            // A concurrent release freed capacity between the CAS and the re-read.
            if (storeInventory.casReserve(storeId, sku, qty) == 1) {
                return new Hold(storeId, sku, qty, 0);
            }
            pool = storeInventory.findByStoreIdAndSku(storeId, sku).orElse(null);
            if (pool == null) {
                return null;
            }
            available = available(pool);
            if (available >= qty) {
                // Capacity still looks available but keeps losing the CAS: report a retryable miss.
                return null;
            }
        }

        if (properties.getConflictPolicy() != InventoryProperties.ConflictPolicy.PHYSICAL_PRIORITY) {
            return null;
        }
        if (pool.getAllocatedQty() - pool.getPosHoldQty() < qty) {
            return null;
        }
        if (storeInventory.casReservePhysicalPriority(storeId, sku, qty) != 1) {
            return null;
        }
        int shortfallQty = qty - Math.max(available, 0);
        return new Hold(storeId, sku, qty, shortfallQty);
    }

    private static int available(StoreInventoryEntity pool) {
        return pool.getAllocatedQty() - pool.getOnlineHoldQty() - pool.getPosHoldQty();
    }

    private void releaseHolds(List<Hold> holds) {
        for (int i = holds.size() - 1; i >= 0; i--) {
            Hold hold = holds.get(i);
            if (hold.qty() == 0) {
                continue;
            }
            if (storeInventory.casRelease(hold.storeId(), hold.sku(), hold.qty()) != 1) {
                throw new IllegalStateException(
                        "Could not compensate inventory hold for "
                                + hold.storeId()
                                + "/"
                                + hold.sku());
            }
        }
    }

    private void transition(long orderId, boolean consume) {
        String target = consume ? STATUS_CONSUMED : STATUS_RELEASED;
        String action = consume ? ACTION_CONSUME : ACTION_RELEASE;

        // Capture every field before the native status CAS clears the persistence context, so a
        // later iteration never touches a detached lazy proxy.
        List<OpenReservation> open = new ArrayList<>();
        for (InventoryReservationEntity reservation :
                reservations.findByOrderIdAndStatus(orderId, STATUS_RESERVED)) {
            open.add(
                    new OpenReservation(
                            reservation.getItem().getId(),
                            reservation.getOrder().getStoreId(),
                            reservation.getSku(),
                            reservation.getQuantity()));
        }

        for (OpenReservation reservation : open) {
            if (reservations.casStatus(
                            orderId, reservation.itemId(), STATUS_RESERVED, target)
                    != 1) {
                continue;
            }
            if (storeInventory.casConsumeOrRelease(
                            reservation.storeId(), reservation.sku(), reservation.qty(), consume)
                    != 1) {
                throw new IllegalStateException(
                        "Store pool did not cover "
                                + action
                                + " for order "
                                + orderId
                                + " item "
                                + reservation.itemId());
            }
            writeCommand(orderId, reservation.itemId(), action);
        }
    }

    private void writeCommand(long orderId, long itemId, String action) {
        String idempotencyKey = action + ":" + orderId + ":" + itemId;
        if (commands.existsByIdempotencyKey(idempotencyKey)) {
            return;
        }
        InventoryCommandEntity command = new InventoryCommandEntity();
        command.setOrder(orders.getReferenceById(orderId));
        command.setItemId(itemId);
        command.setCommandType(action);
        command.setIdempotencyKey(idempotencyKey);
        command.setStatus(COMMAND_PENDING);
        command.setRetryCount(0);
        command.setNextRetryAt(clock.instant());
        commands.save(command);
    }

    private void recordShortfall(OrderSnapshot order, OrderItemSnapshot item, int shortfallQty) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("orderId", order.id());
        detail.put("orderNo", order.orderNo());
        detail.put("itemId", item.id());
        detail.put("sku", item.sku());
        detail.put("qty", shortfallQty);
        detail.put("status", "OPEN");

        AuditLogEntity audit = new AuditLogEntity();
        audit.setAggregateType(STORE_AGGREGATE_TYPE);
        audit.setAggregateId(order.storeId());
        audit.setEventType(EVENT_ONLINE_ALLOCATION_SHORTFALL);
        audit.setOutcome("OPEN");
        audit.setActor(order.terminalId());
        audit.setDetail(toJson(detail));
        audits.save(audit);
    }

    private String toJson(Map<String, Object> detail) {
        try {
            return objectMapper.writeValueAsString(detail);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Could not serialize inventory shortfall detail", e);
        }
    }

    /** One successfully acquired store hold. */
    private record Hold(String storeId, String sku, int qty, int shortfallQty) {}

    /** Reservation values captured before a native CAS clears the persistence context. */
    private record OpenReservation(long itemId, String storeId, String sku, int qty) {}
}
