-- 정산 대사. 모든 문장이 0행이면 합격이다.

-- R1-A: 가용 현금 = 원장 가용 합
SELECT a.account_id, a.cash_available, COALESCE(SUM(l.available_delta), 0) AS ledger_available
FROM trading_account a LEFT JOIN cash_ledger l ON l.account_id = a.account_id
GROUP BY a.account_id
HAVING a.cash_available <> COALESCE(SUM(l.available_delta), 0);

-- R1-B: 예약 현금 = 원장 예약 합
SELECT a.account_id, a.cash_reserved, COALESCE(SUM(l.reserved_delta), 0) AS ledger_reserved
FROM trading_account a LEFT JOIN cash_ledger l ON l.account_id = a.account_id
GROUP BY a.account_id
HAVING a.cash_reserved <> COALESCE(SUM(l.reserved_delta), 0);

-- R2: 예약 현금 = OPEN 매수 주문 합
SELECT a.account_id, a.cash_reserved, COALESCE(SUM(o.reserved_cents), 0) AS open_buy
FROM trading_account a
LEFT JOIN trade_order o ON o.account_id = a.account_id AND o.status = 'OPEN' AND o.side = 'BUY'
GROUP BY a.account_id
HAVING a.cash_reserved <> COALESCE(SUM(o.reserved_cents), 0);

-- R3-A: 보유 수량 = lot 잔량 합
SELECT account_id, symbol, p.quantity, l.lot_quantity
FROM trade_position p
FULL JOIN (
    SELECT account_id, symbol, SUM(remaining_quantity) AS lot_quantity FROM trade_lot GROUP BY account_id, symbol
) l USING (account_id, symbol)
WHERE COALESCE(p.quantity, 0) <> COALESCE(l.lot_quantity, 0);

-- R3-B: 예약 수량 = OPEN 매도 주문 합
SELECT account_id, symbol, p.reserved_quantity, o.open_sell
FROM trade_position p
FULL JOIN (
    SELECT account_id, symbol, SUM(reserved_quantity) AS open_sell
    FROM trade_order WHERE status = 'OPEN' AND side = 'SELL' GROUP BY account_id, symbol
) o USING (account_id, symbol)
WHERE COALESCE(p.reserved_quantity, 0) <> COALESCE(o.open_sell, 0);

-- R3-C: lot과 FILLED 매수 주문 1:1, 내용 일치
SELECT l.order_id, o.id, l.cost_cents, o.fill_cents, l.remaining_quantity, l.remaining_cost_cents
FROM trade_lot l
FULL JOIN (SELECT * FROM trade_order WHERE status = 'FILLED' AND side = 'BUY') o ON o.id = l.order_id
WHERE o.id IS NULL OR l.order_id IS NULL
   OR (l.account_id, l.symbol, l.signal, l.cost_cents, l.acquired_at, l.accepted_at)
      IS DISTINCT FROM (o.account_id, o.symbol, o.signal, o.fill_cents, o.fill_bar_at, o.accepted_at)
   OR l.remaining_quantity > o.fill_quantity
   OR l.remaining_cost_cents > l.cost_cents
   OR (l.remaining_quantity = 0 AND l.remaining_cost_cents <> 0);

-- R3-D: 실현 손익 = 매도 대금 - 소진 원가, 보유 수량 = 매수 체결 - 매도 체결
SELECT account_id, symbol, l.realized, o.sell_cents, l.used_cost, o.bought, o.sold, p.quantity
FROM (
    SELECT account_id, symbol,
           COALESCE(SUM(fill_cents) FILTER (WHERE side = 'SELL'), 0) AS sell_cents,
           COALESCE(SUM(fill_quantity) FILTER (WHERE side = 'BUY'), 0) AS bought,
           COALESCE(SUM(fill_quantity) FILTER (WHERE side = 'SELL'), 0) AS sold
    FROM trade_order WHERE status = 'FILLED' GROUP BY account_id, symbol
) o
FULL JOIN (
    SELECT account_id, symbol, SUM(realized_cents) AS realized, SUM(cost_cents - remaining_cost_cents) AS used_cost
    FROM trade_lot GROUP BY account_id, symbol
) l USING (account_id, symbol)
FULL JOIN trade_position p USING (account_id, symbol)
WHERE COALESCE(l.realized, 0) <> COALESCE(o.sell_cents, 0) - COALESCE(l.used_cost, 0)
   OR COALESCE(o.bought, 0) - COALESCE(o.sold, 0) <> COALESCE(p.quantity, 0);

-- R4-A: FILLED 주문의 반올림 규칙, 체결 원장 1:1, 순현금 이동 일치
SELECT o.id, o.side, o.fill_quantity, o.fill_cents, l.order_id, l.event_type, l.available_delta, l.reserved_delta
FROM (SELECT * FROM trade_order WHERE status = 'FILLED') o
FULL JOIN (SELECT * FROM cash_ledger WHERE event_type IN ('FILL_BUY', 'FILL_SELL')) l ON l.order_id = o.id
WHERE o.id IS NULL OR l.order_id IS NULL
   OR o.account_id IS DISTINCT FROM l.account_id
   OR l.event_type IS DISTINCT FROM 'FILL_' || o.side
   OR (o.side = 'BUY' AND (o.fill_quantity IS DISTINCT FROM COALESCE(o.quantity, trunc((o.amount_cents::numeric / 100) / o.fill_price, 6))
       OR o.fill_cents IS DISTINCT FROM round(o.fill_quantity * o.fill_price * 100)::bigint
       OR o.fill_cents > o.reserved_cents
       OR l.reserved_delta IS DISTINCT FROM -o.reserved_cents
       OR l.available_delta + l.reserved_delta IS DISTINCT FROM -o.fill_cents))
   OR (o.side = 'SELL' AND (o.fill_quantity IS DISTINCT FROM COALESCE(o.quantity, trunc((o.amount_cents::numeric / 100) / o.fill_price, 6))
       OR o.fill_quantity > o.reserved_quantity
       OR o.fill_cents IS DISTINCT FROM trunc(o.fill_quantity * o.fill_price * 100)::bigint
       OR l.reserved_delta IS DISTINCT FROM 0
       OR l.available_delta IS DISTINCT FROM o.fill_cents));

-- R4-B: 주문 상태별로 있어야 할 원장만 정확한 계좌와 금액으로 있다
WITH expected (order_id, account_id, event_type, available_delta, reserved_delta) AS (
    SELECT id, account_id, 'RESERVE', -reserved_cents, reserved_cents FROM trade_order
    WHERE side = 'BUY' AND (status IN ('OPEN', 'FILLED', 'CANCELLED', 'EXPIRED') OR reject_reason IN ('ZERO_FILL', 'PRICE_BUFFER_EXCEEDED'))
    UNION ALL
    SELECT id, account_id, CASE status WHEN 'EXPIRED' THEN 'EXPIRE_RELEASE' ELSE 'CANCEL_RELEASE' END, reserved_cents, -reserved_cents
    FROM trade_order
    WHERE side = 'BUY' AND (status IN ('CANCELLED', 'EXPIRED')
        OR (status = 'REJECTED' AND reject_reason IN ('ZERO_FILL', 'PRICE_BUFFER_EXCEEDED')))
    UNION ALL
    SELECT id, account_id, 'FILL_BUY', reserved_cents - fill_cents, -reserved_cents FROM trade_order
    WHERE side = 'BUY' AND status = 'FILLED'
    UNION ALL
    SELECT id, account_id, 'FILL_SELL', fill_cents, 0 FROM trade_order WHERE side = 'SELL' AND status = 'FILLED'
)
SELECT e.order_id, e.event_type, l.order_id AS ledger_order_id, l.event_type AS ledger_event_type, l.available_delta, l.reserved_delta
FROM expected e
FULL JOIN (SELECT * FROM cash_ledger WHERE order_id IS NOT NULL) l ON l.order_id = e.order_id AND l.event_type = e.event_type
WHERE e.order_id IS NULL OR l.order_id IS NULL
   OR (l.account_id, l.available_delta, l.reserved_delta) IS DISTINCT FROM (e.account_id, e.available_delta, e.reserved_delta);
