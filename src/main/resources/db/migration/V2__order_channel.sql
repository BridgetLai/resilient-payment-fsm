ALTER TABLE t_order
    ADD COLUMN channel VARCHAR(32) NOT NULL DEFAULT 'default' AFTER merchant_id;
