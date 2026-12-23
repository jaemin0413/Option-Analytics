-- JDBC 전용 테이블. users로의 FK는 걸지 않는다: 빈 DB에서는 Flyway가 Hibernate보다 먼저 돈다
CREATE TABLE trading_account (
    account_id     BIGINT PRIMARY KEY,
    cash_available BIGINT NOT NULL CHECK (cash_available >= 0),
    cash_reserved  BIGINT NOT NULL DEFAULT 0 CHECK (cash_reserved >= 0),
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now()
) WITH (fillfactor = 70);

CREATE TABLE trade_order (
    id              BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    account_id      BIGINT NOT NULL REFERENCES trading_account (account_id),
    client_order_id UUID NOT NULL,
    request_hash    VARCHAR(64) NOT NULL,
    symbol          VARCHAR(16) NOT NULL,
    side            VARCHAR(4) NOT NULL CHECK (side IN ('BUY', 'SELL')),
    amount_cents    BIGINT CHECK (amount_cents IS NULL OR amount_cents >= 100),
    quantity        NUMERIC(18, 6) CHECK (quantity IS NULL OR quantity > 0),
    status          VARCHAR(10) NOT NULL CHECK (status IN ('OPEN', 'FILLED', 'CANCELLED', 'REJECTED', 'EXPIRED')),
    reject_reason   VARCHAR(32),
    accepted_at     TIMESTAMPTZ NOT NULL,
    eligible_from   TIMESTAMPTZ NOT NULL,
    closed_at       TIMESTAMPTZ,
    fill_bar_at     TIMESTAMPTZ,
    fill_price      NUMERIC(18, 6),
    fill_quantity   NUMERIC(18, 6),
    fill_cents      BIGINT,
    publication_id  BIGINT,
    signal          VARCHAR(12) CHECK (signal IS NULL OR signal IN ('FOLLOW', 'CONTRARIAN', 'NEUTRAL')),
    UNIQUE (account_id, client_order_id),
    CHECK ((side = 'BUY' AND amount_cents IS NOT NULL AND quantity IS NULL)
        OR (side = 'SELL' AND quantity IS NOT NULL AND amount_cents IS NULL)),
    CHECK (status <> 'FILLED' OR (closed_at IS NOT NULL AND fill_bar_at IS NOT NULL AND fill_price IS NOT NULL
        AND fill_quantity IS NOT NULL AND fill_cents IS NOT NULL AND signal IS NOT NULL
        AND fill_price > 0 AND fill_quantity > 0 AND fill_cents >= 0))
);
CREATE INDEX ix_trade_order_open ON trade_order (account_id, eligible_from) WHERE status = 'OPEN';

CREATE TABLE trade_position (
    account_id        BIGINT NOT NULL REFERENCES trading_account (account_id),
    symbol            VARCHAR(16) NOT NULL,
    quantity          NUMERIC(18, 6) NOT NULL CHECK (quantity >= 0),
    reserved_quantity NUMERIC(18, 6) NOT NULL DEFAULT 0,
    PRIMARY KEY (account_id, symbol),
    CHECK (reserved_quantity >= 0 AND reserved_quantity <= quantity)
);

CREATE TABLE trade_lot (
    order_id             BIGINT PRIMARY KEY REFERENCES trade_order (id),
    account_id           BIGINT NOT NULL REFERENCES trading_account (account_id),
    symbol               VARCHAR(16) NOT NULL,
    signal               VARCHAR(12) NOT NULL CHECK (signal IN ('FOLLOW', 'CONTRARIAN', 'NEUTRAL')),
    cost_cents           BIGINT NOT NULL CHECK (cost_cents > 0),
    remaining_quantity   NUMERIC(18, 6) NOT NULL CHECK (remaining_quantity >= 0),
    remaining_cost_cents BIGINT NOT NULL CHECK (remaining_cost_cents >= 0),
    realized_cents       BIGINT NOT NULL DEFAULT 0,
    acquired_at          TIMESTAMPTZ NOT NULL,
    accepted_at          TIMESTAMPTZ NOT NULL,
    CHECK (remaining_cost_cents <= cost_cents),
    CHECK (remaining_quantity > 0 OR remaining_cost_cents = 0)
);
CREATE INDEX ix_trade_lot_fifo ON trade_lot (account_id, symbol, acquired_at, accepted_at, order_id) WHERE remaining_quantity > 0;

CREATE TABLE cash_ledger (
    id              BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    account_id      BIGINT NOT NULL REFERENCES trading_account (account_id),
    order_id        BIGINT REFERENCES trade_order (id),
    event_type      VARCHAR(16) NOT NULL
        CHECK (event_type IN ('DEPOSIT', 'RESERVE', 'CANCEL_RELEASE', 'EXPIRE_RELEASE', 'FILL_BUY', 'FILL_SELL')),
    available_delta BIGINT NOT NULL,
    reserved_delta  BIGINT NOT NULL,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (order_id, event_type),
    CHECK ((event_type = 'DEPOSIT') = (order_id IS NULL))
);
CREATE UNIQUE INDEX ux_cash_ledger_deposit ON cash_ledger (account_id) WHERE event_type = 'DEPOSIT';
CREATE INDEX ix_cash_ledger_account ON cash_ledger (account_id, id);

CREATE TABLE minute_bar (
    symbol      VARCHAR(16) NOT NULL,
    bar_at      TIMESTAMPTZ NOT NULL,
    open_price  NUMERIC(18, 6) NOT NULL CHECK (open_price > 0),
    close_price NUMERIC(18, 6) NOT NULL CHECK (close_price > 0),
    PRIMARY KEY (symbol, bar_at)
);
