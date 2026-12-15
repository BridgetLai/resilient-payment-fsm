-- Separate the platform tenant from the acquiring-channel merchant and make the
-- retail context optional for web/H5/API orders.

ALTER TABLE t_order
    ADD COLUMN channel_merchant_id VARCHAR(64) NULL AFTER merchant_id,
    ADD COLUMN terminal_type VARCHAR(16) NOT NULL DEFAULT 'POS' AFTER terminal_id,
    ADD COLUMN order_line_mode VARCHAR(16) NOT NULL DEFAULT 'SKU_LINES' AFTER terminal_type,
    ADD COLUMN description VARCHAR(255) NULL AFTER currency;

UPDATE t_order SET channel_merchant_id = merchant_id WHERE channel_merchant_id IS NULL;

ALTER TABLE t_order
    MODIFY COLUMN store_id VARCHAR(64) NULL,
    MODIFY COLUMN terminal_id VARCHAR(64) NULL,
    MODIFY COLUMN basket_id VARCHAR(64) NULL;

-- Replace the global basket guard with a tenant/store-scoped one.
ALTER TABLE t_order DROP INDEX uk_active_basket;
ALTER TABLE t_order DROP COLUMN active_basket_key;
ALTER TABLE t_order
    ADD COLUMN active_basket_key VARCHAR(200)
        GENERATED ALWAYS AS (
            CASE
                WHEN status IN ('PAYING', 'AMOUNT_MISMATCH')
                     AND basket_id IS NOT NULL
                     AND store_id IS NOT NULL
                THEN CONCAT(merchant_id, ':', store_id, ':', basket_id)
                ELSE NULL
            END
        ) STORED;
ALTER TABLE t_order ADD UNIQUE KEY uk_active_basket (active_basket_key);

ALTER TABLE t_order ADD KEY idx_order_tenant_basket (merchant_id, store_id, basket_id);

ALTER TABLE t_order MODIFY COLUMN channel_merchant_id VARCHAR(64) NOT NULL;
