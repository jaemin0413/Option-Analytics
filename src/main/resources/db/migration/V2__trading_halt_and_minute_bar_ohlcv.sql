-- 분할 의심 종목. released_at이 NULL이면 정지 중. 해제는 행을 지우지 않고 시각을 남긴다
CREATE TABLE trading_symbol_halt (
    symbol          VARCHAR(16) PRIMARY KEY,
    reason          VARCHAR(32) NOT NULL,
    detected_at     TIMESTAMPTZ NOT NULL,
    detected_date   DATE NOT NULL,
    reference_price NUMERIC(18, 6),
    observed_price  NUMERIC(18, 6),
    released_at     TIMESTAMPTZ
);

-- 1분봉 OHLCV. V1에서 쌓인 행은 고가·저가를 시가·종가로 채우고 거래량은 0으로 둔다
ALTER TABLE minute_bar
    ADD COLUMN high_price NUMERIC(18, 6),
    ADD COLUMN low_price  NUMERIC(18, 6),
    ADD COLUMN volume     BIGINT NOT NULL DEFAULT 0 CHECK (volume >= 0);

UPDATE minute_bar
SET high_price = GREATEST(open_price, close_price),
    low_price  = LEAST(open_price, close_price)
WHERE high_price IS NULL OR low_price IS NULL;

ALTER TABLE minute_bar
    ALTER COLUMN high_price SET NOT NULL,
    ALTER COLUMN low_price  SET NOT NULL,
    ADD CONSTRAINT minute_bar_high_price_check CHECK (high_price > 0),
    ADD CONSTRAINT minute_bar_low_price_check CHECK (low_price > 0),
    ADD CONSTRAINT minute_bar_ohlc_check CHECK (
        high_price >= GREATEST(open_price, close_price)
        AND low_price <= LEAST(open_price, close_price)
    );
