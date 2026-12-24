ALTER TABLE trade_order
    ADD COLUMN order_type  VARCHAR(6) NOT NULL DEFAULT 'MARKET'
        CONSTRAINT trade_order_order_type_check CHECK (order_type IN ('MARKET', 'LIMIT')),
    ADD COLUMN limit_price NUMERIC(18, 6),
    ADD CONSTRAINT trade_order_limit_price_check CHECK (
        (order_type = 'LIMIT') = (limit_price IS NOT NULL) AND (limit_price IS NULL OR limit_price > 0));

ALTER TABLE minute_bar
    ADD COLUMN high_reported BOOLEAN,
    ADD COLUMN low_reported BOOLEAN;
