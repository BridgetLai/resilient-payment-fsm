-- Baseline schema for the resilient payment FSM.
-- Money is stored in minor currency units as BIGINT.
-- All timestamps are UTC DATETIME(6).

CREATE TABLE t_order (
    id BIGINT NOT NULL AUTO_INCREMENT,
    order_no VARCHAR(64) NOT NULL,
    merchant_id VARCHAR(64) NOT NULL,
    store_id VARCHAR(64) NOT NULL,
    terminal_id VARCHAR(64) NOT NULL,
    basket_id VARCHAR(64) NOT NULL,
    currency CHAR(3) NOT NULL,
    order_amount_minor BIGINT NOT NULL,
    paid_amount_minor BIGINT NULL,
    channel_tx_id VARCHAR(128) NULL,
    status VARCHAR(32) NOT NULL,
    version BIGINT NOT NULL,
    need_reconcile TINYINT NOT NULL DEFAULT 0,
    gateway_closed TINYINT NOT NULL DEFAULT 0,
    payment_timeout_at DATETIME(6) NOT NULL,
    pay_failed_at DATETIME(6) NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    -- Only PAYING and AMOUNT_MISMATCH block a new order for the same basket.
    -- PAY_FAILED is final and must not block a retry, so it maps to NULL.
    active_basket_key VARCHAR(64) GENERATED ALWAYS AS (
        CASE WHEN status IN ('PAYING', 'AMOUNT_MISMATCH') THEN basket_id ELSE NULL END
    ) STORED,
    PRIMARY KEY (id),
    UNIQUE KEY uk_order_no (order_no),
    UNIQUE KEY uk_active_basket (active_basket_key),
    KEY idx_order_basket (basket_id),
    KEY idx_order_status (status)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE t_order_item (
    id BIGINT NOT NULL AUTO_INCREMENT,
    order_id BIGINT NOT NULL,
    sku VARCHAR(64) NOT NULL,
    qty INT NOT NULL,
    unit_price_minor BIGINT NOT NULL,
    refundable_qty INT NOT NULL,
    refundable_amount_minor BIGINT NOT NULL,
    version BIGINT NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    KEY idx_order_item_order (order_id),
    CONSTRAINT fk_order_item_order FOREIGN KEY (order_id) REFERENCES t_order (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE t_refund_order (
    id BIGINT NOT NULL AUTO_INCREMENT,
    refund_id VARCHAR(128) NOT NULL,
    order_id BIGINT NOT NULL,
    item_id BIGINT NULL,
    amount_minor BIGINT NOT NULL,
    settled_amount_minor BIGINT NULL,
    refunded_qty INT NOT NULL DEFAULT 0,
    status VARCHAR(32) NOT NULL,
    failure_code VARCHAR(64) NULL,
    version BIGINT NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    UNIQUE KEY uk_refund_id (refund_id),
    KEY idx_refund_order (order_id),
    CONSTRAINT fk_refund_order_order FOREIGN KEY (order_id) REFERENCES t_order (id),
    CONSTRAINT fk_refund_order_item FOREIGN KEY (item_id) REFERENCES t_order_item (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

-- Gateway task outbox: REFUND, STATUS_CHECK, CLOSE_ORDER.
CREATE TABLE t_gateway_outbox (
    id BIGINT NOT NULL AUTO_INCREMENT,
    aggregate_type VARCHAR(64) NOT NULL,
    aggregate_id VARCHAR(64) NOT NULL,
    task_type VARCHAR(64) NOT NULL,
    payload JSON NOT NULL,
    status VARCHAR(32) NOT NULL,
    retry_count INT NOT NULL DEFAULT 0,
    next_retry_at DATETIME(6) NOT NULL,
    last_error VARCHAR(1024) NULL,
    version BIGINT NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    KEY idx_gateway_outbox_status_retry (status, next_retry_at),
    KEY idx_gateway_outbox_aggregate (aggregate_type, aggregate_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

-- Audit intent outbox: written in the business transaction, materialised by the audit relay.
CREATE TABLE t_audit_outbox (
    id BIGINT NOT NULL AUTO_INCREMENT,
    event_id CHAR(36) NOT NULL,
    aggregate_type VARCHAR(64) NOT NULL,
    aggregate_id VARCHAR(64) NOT NULL,
    event_type VARCHAR(64) NOT NULL,
    occurred_at DATETIME(6) NOT NULL,
    actor VARCHAR(128) NULL,
    payload JSON NOT NULL,
    status VARCHAR(16) NOT NULL,
    retry_count INT NOT NULL DEFAULT 0,
    next_retry_at DATETIME(6) NOT NULL,
    last_error VARCHAR(1024) NULL,
    version BIGINT NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    UNIQUE KEY uk_audit_outbox_event_id (event_id),
    KEY idx_audit_outbox_status_retry (status, next_retry_at),
    KEY idx_audit_outbox_aggregate_time (aggregate_type, aggregate_id, occurred_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE t_audit_log (
    id BIGINT NOT NULL AUTO_INCREMENT,
    event_id CHAR(36) NULL,
    aggregate_type VARCHAR(64) NOT NULL,
    aggregate_id VARCHAR(64) NOT NULL,
    `event` VARCHAR(64) NOT NULL,
    from_state VARCHAR(32) NULL,
    to_state VARCHAR(32) NULL,
    outcome VARCHAR(32) NOT NULL,
    actor VARCHAR(128) NULL,
    occurred_at DATETIME(6) NULL,
    detail JSON NULL,
    version BIGINT NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    UNIQUE KEY uk_audit_event_id (event_id),
    KEY idx_audit_aggregate_time (aggregate_type, aggregate_id, occurred_at),
    KEY idx_audit_created (created_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE t_webhook_callback (
    id BIGINT NOT NULL AUTO_INCREMENT,
    callback_id VARCHAR(128) NOT NULL,
    source VARCHAR(32) NOT NULL,
    event_type VARCHAR(64) NOT NULL,
    verification_result VARCHAR(32) NOT NULL,
    processing_outcome VARCHAR(64) NULL,
    raw_payload JSON NOT NULL,
    replay_marker TINYINT NOT NULL DEFAULT 0,
    version BIGINT NOT NULL,
    received_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    UNIQUE KEY uk_callback_id (callback_id),
    KEY idx_callback_received (received_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE t_store_inventory (
    id BIGINT NOT NULL AUTO_INCREMENT,
    store_id VARCHAR(64) NOT NULL,
    sku VARCHAR(64) NOT NULL,
    allocated_qty INT NOT NULL,
    online_hold_qty INT NOT NULL DEFAULT 0,
    pos_hold_qty INT NOT NULL DEFAULT 0,
    safety_stock INT NOT NULL DEFAULT 0,
    version BIGINT NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    UNIQUE KEY uk_store_sku (store_id, sku)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE t_inventory_reservation (
    id BIGINT NOT NULL AUTO_INCREMENT,
    order_id BIGINT NOT NULL,
    item_id BIGINT NOT NULL,
    sku VARCHAR(64) NOT NULL,
    quantity INT NOT NULL,
    status VARCHAR(16) NOT NULL,
    shortfall_qty INT NOT NULL DEFAULT 0,
    version BIGINT NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    UNIQUE KEY uk_reservation_order_item (order_id, item_id),
    KEY idx_reservation_order (order_id),
    CONSTRAINT fk_reservation_order FOREIGN KEY (order_id) REFERENCES t_order (id),
    CONSTRAINT fk_reservation_item FOREIGN KEY (item_id) REFERENCES t_order_item (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE t_inventory_command (
    id BIGINT NOT NULL AUTO_INCREMENT,
    order_id BIGINT NOT NULL,
    item_id BIGINT NOT NULL,
    command_type VARCHAR(16) NOT NULL,
    idempotency_key VARCHAR(160) NOT NULL,
    status VARCHAR(16) NOT NULL,
    retry_count INT NOT NULL DEFAULT 0,
    next_retry_at DATETIME(6) NOT NULL,
    last_error VARCHAR(1024) NULL,
    version BIGINT NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    UNIQUE KEY uk_inventory_command_idempotency (idempotency_key),
    KEY idx_inventory_command_status_retry (status, next_retry_at),
    KEY idx_inventory_command_order (order_id),
    CONSTRAINT fk_inventory_command_order FOREIGN KEY (order_id) REFERENCES t_order (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;
