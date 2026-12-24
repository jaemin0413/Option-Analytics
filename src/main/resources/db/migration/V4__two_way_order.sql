-- 수량 매수와 금액 매도. amount_cents·quantity는 요청값이고 reserved_*는 실제로 잠근 값이다
ALTER TABLE trade_order
    ADD COLUMN reserved_cents    BIGINT,
    ADD COLUMN reserved_quantity NUMERIC(18, 6),
    ADD COLUMN reference_price   NUMERIC(18, 6);

UPDATE trade_order SET reserved_cents = amount_cents, reserved_quantity = quantity;

-- trade_order_check는 V1의 "매수는 금액, 매도는 수량" 제약이다
-- 금액 매수와 수량 매도는 요청값이 곧 예약이다
ALTER TABLE trade_order
    DROP CONSTRAINT trade_order_check,
    ADD CONSTRAINT trade_order_amount_xor_quantity_check CHECK (num_nonnulls(amount_cents, quantity) = 1),
    ADD CONSTRAINT trade_order_reservation_check CHECK (
        (side = 'BUY' AND reserved_cents IS NOT NULL AND reserved_cents > 0 AND reserved_quantity IS NULL
            AND reserved_cents = COALESCE(amount_cents, reserved_cents))
        OR (side = 'SELL' AND reserved_quantity IS NOT NULL AND reserved_quantity > 0 AND reserved_cents IS NULL
            AND reserved_quantity = COALESCE(quantity, reserved_quantity)));
