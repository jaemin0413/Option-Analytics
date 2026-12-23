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
