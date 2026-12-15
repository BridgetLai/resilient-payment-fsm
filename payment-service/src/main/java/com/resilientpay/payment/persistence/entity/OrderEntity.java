package com.resilientpay.payment.persistence.entity;

import com.resilientpay.payment.domain.order.OrderLineMode;
import com.resilientpay.payment.domain.order.OrderState;
import com.resilientpay.payment.domain.order.TerminalType;
import jakarta.persistence.CascadeType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.OneToMany;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

/**
 * Persistence representation of an order and its owned children.
 *
 * <p>Business rules stay in the domain and services. The optimistic {@link Version} column here
 * only protects JPA writes; state transitions use the native CAS queries added later.
 */
@Entity
@Table(name = "t_order")
public class OrderEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "order_no", nullable = false, unique = true, length = 64)
    private String orderNo;

    @Column(name = "merchant_id", nullable = false, length = 64)
    private String merchantId;

    @Column(name = "channel_merchant_id", nullable = false, length = 64)
    private String channelMerchantId;

    @Column(name = "channel", nullable = false, length = 32)
    private String channel = "default";

    @Column(name = "store_id", length = 64)
    private String storeId;

    @Column(name = "terminal_id", length = 64)
    private String terminalId;

    @Column(name = "basket_id", length = 64)
    private String basketId;

    @Enumerated(EnumType.STRING)
    @Column(name = "terminal_type", nullable = false, length = 16)
    private TerminalType terminalType = TerminalType.POS;

    @Enumerated(EnumType.STRING)
    @Column(name = "order_line_mode", nullable = false, length = 16)
    private OrderLineMode orderLineMode = OrderLineMode.SKU_LINES;

    @Column(name = "currency", nullable = false, length = 3)
    private String currency;

    @Column(name = "description", length = 255)
    private String description;

    @Column(name = "order_amount_minor", nullable = false)
    private long orderAmountMinor;

    @Column(name = "paid_amount_minor")
    private Long paidAmountMinor;

    @Column(name = "channel_tx_id", length = 128)
    private String channelTxId;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 32)
    private OrderState status;

    @Version
    @Column(name = "version", nullable = false)
    private long version;

    @Column(name = "need_reconcile", nullable = false)
    private boolean needReconcile;

    @Column(name = "gateway_closed", nullable = false)
    private boolean gatewayClosed;

    @Column(name = "payment_timeout_at", nullable = false)
    private Instant paymentTimeoutAt;

    @Column(name = "pay_failed_at")
    private Instant payFailedAt;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @UpdateTimestamp
    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @OneToMany(mappedBy = "order", cascade = CascadeType.ALL, orphanRemoval = true)
    private List<OrderItemEntity> items = new ArrayList<>();

    @OneToMany(mappedBy = "order", cascade = CascadeType.ALL, orphanRemoval = true)
    private List<RefundOrderEntity> refunds = new ArrayList<>();

    public OrderEntity() {}

    public Long getId() {
        return id;
    }

    public String getOrderNo() {
        return orderNo;
    }

    public void setOrderNo(String orderNo) {
        this.orderNo = orderNo;
    }

    public String getMerchantId() {
        return merchantId;
    }

    public String getChannelMerchantId() {
        return channelMerchantId;
    }

    public void setChannelMerchantId(String channelMerchantId) {
        this.channelMerchantId = channelMerchantId;
    }

    public TerminalType getTerminalType() {
        return terminalType;
    }

    public void setTerminalType(TerminalType terminalType) {
        this.terminalType = terminalType;
    }

    public OrderLineMode getOrderLineMode() {
        return orderLineMode;
    }

    public void setOrderLineMode(OrderLineMode orderLineMode) {
        this.orderLineMode = orderLineMode;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public String getChannel() {
        return channel;
    }

    public void setChannel(String channel) {
        this.channel = channel;
    }

    public void setMerchantId(String merchantId) {
        this.merchantId = merchantId;
    }

    public String getStoreId() {
        return storeId;
    }

    public void setStoreId(String storeId) {
        this.storeId = storeId;
    }

    public String getTerminalId() {
        return terminalId;
    }

    public void setTerminalId(String terminalId) {
        this.terminalId = terminalId;
    }

    public String getBasketId() {
        return basketId;
    }

    public void setBasketId(String basketId) {
        this.basketId = basketId;
    }

    public String getCurrency() {
        return currency;
    }

    public void setCurrency(String currency) {
        this.currency = currency;
    }

    public long getOrderAmountMinor() {
        return orderAmountMinor;
    }

    public void setOrderAmountMinor(long orderAmountMinor) {
        this.orderAmountMinor = orderAmountMinor;
    }

    public Long getPaidAmountMinor() {
        return paidAmountMinor;
    }

    public void setPaidAmountMinor(Long paidAmountMinor) {
        this.paidAmountMinor = paidAmountMinor;
    }

    public String getChannelTxId() {
        return channelTxId;
    }

    public void setChannelTxId(String channelTxId) {
        this.channelTxId = channelTxId;
    }

    public OrderState getStatus() {
        return status;
    }

    public void setStatus(OrderState status) {
        this.status = status;
    }

    public long getVersion() {
        return version;
    }

    public boolean isNeedReconcile() {
        return needReconcile;
    }

    public void setNeedReconcile(boolean needReconcile) {
        this.needReconcile = needReconcile;
    }

    public boolean isGatewayClosed() {
        return gatewayClosed;
    }

    public void setGatewayClosed(boolean gatewayClosed) {
        this.gatewayClosed = gatewayClosed;
    }

    public Instant getPaymentTimeoutAt() {
        return paymentTimeoutAt;
    }

    public void setPaymentTimeoutAt(Instant paymentTimeoutAt) {
        this.paymentTimeoutAt = paymentTimeoutAt;
    }

    public Instant getPayFailedAt() {
        return payFailedAt;
    }

    public void setPayFailedAt(Instant payFailedAt) {
        this.payFailedAt = payFailedAt;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public List<OrderItemEntity> getItems() {
        return items;
    }

    public List<RefundOrderEntity> getRefunds() {
        return refunds;
    }

    /**
     * Adds an item and wires the owning side of the association.
     *
     * @param item item to add
     */
    public void addItem(OrderItemEntity item) {
        item.setOrder(this);
        items.add(item);
    }

    /**
     * Adds a refund and wires the owning side of the association.
     *
     * @param refund refund to add
     */
    public void addRefund(RefundOrderEntity refund) {
        refund.setOrder(this);
        refunds.add(refund);
    }
}
