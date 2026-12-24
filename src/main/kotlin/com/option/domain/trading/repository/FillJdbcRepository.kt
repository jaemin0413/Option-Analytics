package com.option.domain.trading.repository

import com.option.domain.trading.vo.LedgerEventType
import com.option.domain.trading.vo.OrderSide
import com.option.domain.trading.vo.RejectReason
import com.option.domain.trading.vo.SignalType
import com.option.global.common.setInstant
import com.option.global.common.setLongOrNull
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.PreparedStatementSetter
import org.springframework.jdbc.core.RowMapper
import org.springframework.stereotype.Repository
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.temporal.ChronoUnit

data class FillableOrder(
    val id: Long,
    val accountId: Long,
    val symbol: String,
    val side: OrderSide,
    val amountCents: Long?,
    val quantity: BigDecimal?,
    val reservedCents: Long?,
    val reservedQuantity: BigDecimal?,
    val barAt: Instant,
    val fillPrice: BigDecimal,
    val dayOpen: BigDecimal,
    val previousClose: BigDecimal?,
    val publicationId: Long?,
    val grade: String?,
    val acceptedAt: Instant,
    val halted: Boolean,
    // 해제한 정지의 감지일까지의 봉은 분할 판정을 다시 하지 않는다
    val splitCleared: Boolean,
)

data class LatestBar(
    val barAt: Instant,
    val price: BigDecimal,
    val dayOpen: BigDecimal,
    val previousClose: BigDecimal?,
    val publicationId: Long?,
    val grade: String?,
    val halted: Boolean,
    val splitCleared: Boolean,
)

data class HeldDayOpen(
    val symbol: String,
    val barAt: Instant,
    val dayOpen: BigDecimal,
    val previousClose: BigDecimal?,
)

data class SymbolHalt(
    val symbol: String,
    val reason: String,
    val detectedAt: Instant,
    val detectedDate: LocalDate,
    val referencePrice: BigDecimal?,
    val observedPrice: BigDecimal?,
)

class Lot(
    val orderId: Long,
    val accountId: Long,
    val symbol: String,
    val signal: SignalType,
    val costCents: Long,
    var remainingQuantity: BigDecimal,
    var remainingCostCents: Long,
    var realizedCents: Long,
    val acquiredAt: Instant,
    val acceptedAt: Instant,
)

data class FilledOrder(
    val id: Long,
    val barAt: Instant,
    val price: BigDecimal,
    val quantity: BigDecimal,
    val cents: Long,
    val publicationId: Long?,
    val signal: SignalType,
)

data class PositionKey(val accountId: Long, val symbol: String) : Comparable<PositionKey> {
    override fun compareTo(other: PositionKey): Int = compareValuesBy(this, other, { it.accountId }, { it.symbol })
}

// released는 풀 예약 수량. 금액 매도는 체결 수량(sold)보다 크고, 거절은 sold 없이 released만 있다
data class PositionChange(
    val bought: BigDecimal = BigDecimal.ZERO,
    val sold: BigDecimal = BigDecimal.ZERO,
    val released: BigDecimal = BigDecimal.ZERO,
)

data class LedgerEntry(
    val accountId: Long,
    val orderId: Long,
    val type: LedgerEventType,
    val availableDelta: Long,
    val reservedDelta: Long,
)

data class ExpiredOrder(
    val id: Long,
    val accountId: Long,
    val symbol: String,
    val side: OrderSide,
    val reservedCents: Long?,
    val reservedQuantity: BigDecimal?,
)

// 체결, 만료, 취소가 같은 분봉 조건을 사용한다. o는 주문, b는 분봉이다.
internal const val ORDER_BAR_ELIGIBLE = """
    b.symbol = o.symbol AND b.bar_at >= o.eligible_from
    AND b.bar_at < COALESCE((SELECT s.close_at FROM market_session s WHERE s.close_at > o.eligible_from
                            ORDER BY s.close_at LIMIT 1), 'infinity'::timestamptz)
    AND (o.limit_price IS NULL OR (o.side = 'BUY' AND b.low_price <= o.limit_price)
        OR (o.side = 'SELL' AND b.high_price >= o.limit_price))
"""

internal const val ORDER_BAR_NOT_HALTED = """
    NOT EXISTS (SELECT 1 FROM trading_symbol_halt h
                WHERE h.symbol = b.symbol AND h.released_at IS NULL
                  AND h.detected_date <= (b.bar_at AT TIME ZONE 'America/New_York')::date)
"""

@Repository
class FillJdbcRepository(private val jdbc: JdbcTemplate) {

    fun candidateAccounts(cutoff: Instant): List<Long> = jdbc.query(
        "SELECT DISTINCT account_id FROM trade_order WHERE status = 'OPEN' AND eligible_from <= ? ORDER BY account_id",
        PreparedStatementSetter { it.setInstant(1, cutoff) },
        RowMapper { rs, _ -> rs.getLong(1) },
    )

    // 다른 워커나 접수가 잡은 계좌는 1초까지 기다린다
    fun lockAccount(accountId: Long): Boolean {
        jdbc.execute("SET LOCAL lock_timeout = '1s'")
        return jdbc.query(
            "SELECT account_id FROM trading_account WHERE account_id = ? FOR NO KEY UPDATE",
            PreparedStatementSetter { it.setLong(1, accountId) },
            RowMapper { rs, _ -> rs.getLong(1) },
        ).isNotEmpty()
    }

    // 계좌를 잠근 뒤 새 문장으로 읽어야 그 사이의 취소가 보인다
    fun fillableOrders(accountId: Long, watermark: Instant): List<FillableOrder> = jdbc.query(
        """
        SELECT o.id, o.account_id, o.symbol, o.side, o.amount_cents, o.quantity, o.reserved_cents, o.reserved_quantity,
               o.accepted_at, $BAR_CONTEXT_COLUMNS
        FROM trade_order o
        CROSS JOIN LATERAL (
            SELECT b.bar_at, $FILL_PRICE AS fill_price FROM minute_bar b
            WHERE b.bar_at <= ? AND $ORDER_BAR_ELIGIBLE
            ORDER BY b.bar_at LIMIT 1
        ) bar
        ${barContext("o.symbol", "o.accepted_at")}
        WHERE o.account_id = ? AND o.status = 'OPEN' AND o.eligible_from <= ?
        ORDER BY bar.bar_at, o.accepted_at, o.id
        """,
        PreparedStatementSetter {
            it.setInstant(1, watermark)
            it.setLong(2, accountId)
            it.setInstant(3, watermark)
        },
        RowMapper { rs, _ ->
            FillableOrder(
                id = rs.getLong("id"),
                accountId = rs.getLong("account_id"),
                symbol = rs.getString("symbol"),
                side = OrderSide.valueOf(rs.getString("side")),
                amountCents = rs.getObject("amount_cents") as Long?,
                quantity = rs.getBigDecimal("quantity"),
                reservedCents = rs.getObject("reserved_cents") as Long?,
                reservedQuantity = rs.getBigDecimal("reserved_quantity"),
                barAt = rs.instant("bar_at")!!,
                fillPrice = rs.getBigDecimal("fill_price"),
                dayOpen = rs.getBigDecimal("day_open"),
                previousClose = rs.getBigDecimal("close_raw"),
                publicationId = rs.getObject("publication_id") as Long?,
                grade = rs.getString("grade"),
                acceptedAt = rs.instant("accepted_at")!!,
                halted = rs.getBoolean("halted"),
                splitCleared = rs.getBoolean("split_cleared"),
            )
        },
    )

    fun latestBar(symbol: String, from: Instant, through: Instant, acceptedAt: Instant): LatestBar? = jdbc.query(
        """
        SELECT $BAR_CONTEXT_COLUMNS
        FROM (
            SELECT b.symbol, b.bar_at, b.close_price AS fill_price FROM minute_bar b
            WHERE b.symbol = ? AND b.bar_at BETWEEN ? AND ?
            ORDER BY b.bar_at DESC LIMIT 1
        ) bar
        ${barContext("bar.symbol", "?")}
        """,
        PreparedStatementSetter {
            it.setString(1, symbol)
            it.setInstant(2, from)
            it.setInstant(3, through)
            it.setInstant(4, acceptedAt)
        },
        RowMapper { rs, _ ->
            LatestBar(
                barAt = rs.instant("bar_at")!!,
                price = rs.getBigDecimal("fill_price"),
                dayOpen = rs.getBigDecimal("day_open"),
                previousClose = rs.getBigDecimal("close_raw"),
                publicationId = rs.getObject("publication_id") as Long?,
                grade = rs.getString("grade"),
                halted = rs.getBoolean("halted"),
                splitCleared = rs.getBoolean("split_cleared"),
            )
        },
    ).firstOrNull()

    // 보유 종목의 산 날 이후 거래일별 첫 봉. 정지 해제 이후의 미확인 날짜를 오래된 순으로 본다
    // shortcut: 최근 10일만 본다. 수집이 그보다 오래 멈추면 그 앞의 분할은 주문이 있을 때만 잡힌다
    fun heldDayOpens(watermark: Instant): List<HeldDayOpen> = jdbc.query(
        """
        SELECT held.symbol, first.bar_at, first.open_price, prev.close_raw
        FROM (SELECT symbol, MIN(acquired_at) AS acquired_at FROM trade_lot WHERE remaining_quantity > 0 GROUP BY symbol) held
        JOIN market_session s ON s.open_at > held.acquired_at AND s.open_at <= ? AND s.open_at >= ?
        CROSS JOIN LATERAL (
            SELECT b.bar_at, b.open_price FROM minute_bar b
            WHERE b.symbol = held.symbol AND b.bar_at >= s.open_at AND b.bar_at < s.close_at AND b.bar_at <= ?
            ORDER BY b.bar_at LIMIT 1
        ) first
        LEFT JOIN LATERAL (
            ${previousClose("held.symbol", "s.session_date")}
        ) prev ON true
        LEFT JOIN trading_symbol_halt h ON h.symbol = held.symbol
        WHERE h.symbol IS NULL OR (h.released_at IS NOT NULL AND s.session_date > $CLEARED_THROUGH)
        ORDER BY s.session_date, held.symbol
        """,
        PreparedStatementSetter {
            it.setInstant(1, watermark)
            it.setInstant(2, watermark.minus(10, ChronoUnit.DAYS))
            it.setInstant(3, watermark)
        },
        RowMapper { rs, _ ->
            HeldDayOpen(rs.getString("symbol"), rs.instant("bar_at")!!, rs.getBigDecimal("open_price"), rs.getBigDecimal("close_raw"))
        },
    )

    // 보유하거나 주문이 대기 중인 종목. 유니버스에서 빠져도 분봉은 받아야 체결된다
    fun activeSymbols(): List<String> = jdbc.queryForList(
        "SELECT symbol FROM trade_position WHERE quantity > 0 UNION SELECT symbol FROM trade_order WHERE status = 'OPEN'",
        String::class.java,
    )

    fun openLots(accountId: Long, symbols: Collection<String>): List<Lot> = jdbc.query(
        "SELECT * FROM trade_lot WHERE account_id = ? AND symbol = ANY (?) AND remaining_quantity > 0 " +
            "ORDER BY symbol, acquired_at, accepted_at, order_id",
        PreparedStatementSetter { ps ->
            ps.setLong(1, accountId)
            ps.setArray(2, ps.connection.createArrayOf("varchar", symbols.toTypedArray()))
        },
        RowMapper { rs, _ ->
            Lot(
                orderId = rs.getLong("order_id"),
                accountId = rs.getLong("account_id"),
                symbol = rs.getString("symbol"),
                signal = SignalType.valueOf(rs.getString("signal")),
                costCents = rs.getLong("cost_cents"),
                remainingQuantity = rs.getBigDecimal("remaining_quantity"),
                remainingCostCents = rs.getLong("remaining_cost_cents"),
                realizedCents = rs.getLong("realized_cents"),
                acquiredAt = rs.instant("acquired_at")!!,
                acceptedAt = rs.instant("accepted_at")!!,
            )
        },
    )

    fun markFilled(orders: List<FilledOrder>, closedAt: Instant) {
        jdbc.batchExactlyOne(
            "UPDATE trade_order SET status = 'FILLED', closed_at = ?, fill_bar_at = ?, fill_price = ?, fill_quantity = ?, " +
                "fill_cents = ?, publication_id = ?, signal = ? WHERE id = ? AND status = 'OPEN'",
            orders,
        ) {
            setInstant(1, closedAt)
            setInstant(2, it.barAt)
            setBigDecimal(3, it.price)
            setBigDecimal(4, it.quantity)
            setLong(5, it.cents)
            setLongOrNull(6, it.publicationId)
            setString(7, it.signal.name)
            setLong(8, it.id)
        }
    }

    fun markRejected(rejections: List<Pair<Long, RejectReason>>, closedAt: Instant) {
        jdbc.batchExactlyOne(
            "UPDATE trade_order SET status = 'REJECTED', reject_reason = ?, closed_at = ? WHERE id = ? AND status = 'OPEN'",
            rejections,
        ) { (orderId, reason) ->
            setString(1, reason.name)
            setInstant(2, closedAt)
            setLong(3, orderId)
        }
    }

    // 키 순서대로 한 행씩. 매도만 있는 행도 INSERT 후보의 CHECK를 통과하도록 매수분만 VALUES에 넣는다
    fun applyPositions(changes: Map<PositionKey, PositionChange>) {
        jdbc.batchExactlyOne(
            "INSERT INTO trade_position AS p (account_id, symbol, quantity) VALUES (?, ?, ?) " +
                "ON CONFLICT (account_id, symbol) DO UPDATE " +
                "SET quantity = p.quantity + EXCLUDED.quantity - ?, reserved_quantity = p.reserved_quantity - ?",
            changes.entries.toList(),
        ) { (key, change) ->
            setLong(1, key.accountId)
            setString(2, key.symbol)
            setBigDecimal(3, change.bought)
            setBigDecimal(4, change.sold)
            setBigDecimal(5, change.released)
        }
    }

    fun insertLots(lots: List<Lot>) {
        jdbc.batchExactlyOne(
            "INSERT INTO trade_lot (order_id, account_id, symbol, signal, cost_cents, remaining_quantity, remaining_cost_cents, " +
                "realized_cents, acquired_at, accepted_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            lots,
        ) {
            setLong(1, it.orderId)
            setLong(2, it.accountId)
            setString(3, it.symbol)
            setString(4, it.signal.name)
            setLong(5, it.costCents)
            setBigDecimal(6, it.remainingQuantity)
            setLong(7, it.remainingCostCents)
            setLong(8, it.realizedCents)
            setInstant(9, it.acquiredAt)
            setInstant(10, it.acceptedAt)
        }
    }

    fun updateLots(lots: List<Lot>) {
        jdbc.batchExactlyOne(
            "UPDATE trade_lot SET remaining_quantity = ?, remaining_cost_cents = ?, realized_cents = ? WHERE order_id = ?",
            lots,
        ) {
            setBigDecimal(1, it.remainingQuantity)
            setLong(2, it.remainingCostCents)
            setLong(3, it.realizedCents)
            setLong(4, it.orderId)
        }
    }

    // 원장을 쓰고 같은 합계를 계좌에 반영한다
    fun applyCash(entries: List<LedgerEntry>) {
        jdbc.batchExactlyOne(
            "INSERT INTO cash_ledger (account_id, order_id, event_type, available_delta, reserved_delta) VALUES (?, ?, ?, ?, ?)",
            entries,
        ) {
            setLong(1, it.accountId)
            setLong(2, it.orderId)
            setString(3, it.type.name)
            setLong(4, it.availableDelta)
            setLong(5, it.reservedDelta)
        }
        jdbc.batchExactlyOne(
            "UPDATE trading_account SET cash_available = cash_available + ?, cash_reserved = cash_reserved + ? WHERE account_id = ?",
            entries.groupBy { it.accountId }.entries.sortedBy { it.key },
        ) { (accountId, own) ->
            setLong(1, own.sumOf { it.availableDelta })
            setLong(2, own.sumOf { it.reservedDelta })
            setLong(3, accountId)
        }
    }

    fun expire(accountId: Long, cutoff: Instant, closedAt: Instant): List<ExpiredOrder> = jdbc.query(
        // 유효 거래일 안에 체결할 분봉이 있는 주문은 만료시키지 않는다. 분할 정지로 보류한 봉은 없는 것으로 본다
        """
        UPDATE trade_order AS o SET status = 'EXPIRED', closed_at = ?
        WHERE o.account_id = ? AND o.status = 'OPEN' AND o.eligible_from <= ?
          AND NOT EXISTS (
            SELECT 1 FROM minute_bar b
            WHERE b.bar_at <= ? AND $ORDER_BAR_ELIGIBLE AND $ORDER_BAR_NOT_HALTED)
        RETURNING id, account_id, symbol, side, reserved_cents, reserved_quantity
        """,
        PreparedStatementSetter {
            it.setInstant(1, closedAt)
            it.setLong(2, accountId)
            it.setInstant(3, cutoff)
            it.setInstant(4, cutoff)
        },
        RowMapper { rs, _ ->
            ExpiredOrder(
                id = rs.getLong("id"),
                accountId = rs.getLong("account_id"),
                symbol = rs.getString("symbol"),
                side = OrderSide.valueOf(rs.getString("side")),
                reservedCents = rs.getObject("reserved_cents") as Long?,
                reservedQuantity = rs.getBigDecimal("reserved_quantity"),
            )
        },
    )

    // 여러 워커가 같은 순서로 넣도록 종목 순. 해제한 종목은 해제일까지의 감지를 다시 정지하지 않는다
    fun recordHalts(halts: List<SymbolHalt>): Int =
        jdbc.batch(
            "INSERT INTO trading_symbol_halt AS h (symbol, reason, detected_at, detected_date, reference_price, observed_price) " +
                "VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT (symbol) DO UPDATE SET reason = EXCLUDED.reason, " +
                "detected_at = EXCLUDED.detected_at, detected_date = EXCLUDED.detected_date, " +
                "reference_price = EXCLUDED.reference_price, observed_price = EXCLUDED.observed_price, released_at = NULL " +
                "WHERE h.released_at IS NOT NULL AND $CLEARED_THROUGH < EXCLUDED.detected_date",
            halts.sortedBy { it.symbol },
        ) {
            setString(1, it.symbol)
            setString(2, it.reason)
            setInstant(3, it.detectedAt)
            setObject(4, it.detectedDate)
            setBigDecimal(5, it.referencePrice)
            setBigDecimal(6, it.observedPrice)
        }.sum()

    fun releaseHalt(symbol: String, at: Instant = Instant.now()): Boolean = jdbc.update(
        "UPDATE trading_symbol_halt SET released_at = ? WHERE symbol = ? AND released_at IS NULL",
        PreparedStatementSetter { statement ->
            statement.setInstant(1, at)
            statement.setString(2, symbol)
        },
    ) == 1

    fun isHalted(symbol: String): Boolean =
        jdbc.queryForList("SELECT 1 FROM trading_symbol_halt WHERE symbol = ? AND released_at IS NULL", symbol).isNotEmpty()

    fun findHalted(symbols: Collection<String>): Set<String> {
        if (symbols.isEmpty()) return emptySet()
        return jdbc.query(
            "SELECT symbol FROM trading_symbol_halt WHERE symbol = ANY (?) AND released_at IS NULL",
            PreparedStatementSetter { it.setArray(1, it.connection.createArrayOf("varchar", symbols.toTypedArray())) },
            RowMapper { rs, _ -> rs.getString("symbol") },
        ).toSet()
    }

    fun releasePositions(quantities: Map<PositionKey, BigDecimal>) {
        jdbc.batchExactlyOne(
            "UPDATE trade_position SET reserved_quantity = reserved_quantity - ? WHERE account_id = ? AND symbol = ?",
            quantities.entries.toList(),
        ) { (key, quantity) ->
            setBigDecimal(1, quantity)
            setLong(2, key.accountId)
            setString(3, key.symbol)
        }
    }

    private companion object {
        const val CLEARED_THROUGH = "GREATEST(h.detected_date, (h.released_at AT TIME ZONE 'America/New_York')::date)"

        const val FILL_PRICE = "CASE o.side WHEN 'BUY' THEN LEAST(b.open_price, o.limit_price) " +
            "ELSE GREATEST(b.open_price, o.limit_price) END"

        const val BAR_CONTEXT_COLUMNS = """
            bar.bar_at, bar.fill_price, opening.day_open, prev.close_raw, pub.publication_id, t.grade,
            COALESCE(h.released_at IS NULL AND h.detected_date <= (bar.bar_at AT TIME ZONE 'America/New_York')::date, false) AS halted,
            COALESCE(h.released_at IS NOT NULL AND $CLEARED_THROUGH >= (bar.bar_at AT TIME ZONE 'America/New_York')::date, false) AS split_cleared
        """

        fun barContext(symbol: String, acceptedAt: String) = """
            CROSS JOIN LATERAL (
                SELECT f.open_price AS day_open FROM minute_bar f
                WHERE f.symbol = $symbol AND f.bar_at <= bar.bar_at
                  AND f.bar_at >= (((bar.bar_at AT TIME ZONE 'America/New_York')::date)::timestamp AT TIME ZONE 'America/New_York')
                ORDER BY f.bar_at LIMIT 1
            ) opening
            LEFT JOIN LATERAL (
                ${previousClose(symbol, "(bar.bar_at AT TIME ZONE 'America/New_York')::date")}
            ) prev ON true
            LEFT JOIN LATERAL (
                SELECT p.publication_id FROM publication p
                WHERE p.status = 'PUBLISHED' AND p.published_at <= $acceptedAt
                ORDER BY p.session_date DESC, p.publication_id DESC LIMIT 1
            ) pub ON true
            LEFT JOIN ta_score t ON t.publication_id = pub.publication_id AND t.symbol = $symbol
            LEFT JOIN trading_symbol_halt h ON h.symbol = $symbol
        """

        // day 앞의 가장 최근 종가. 일봉(sip)과 분봉 중 날짜가 늦은 쪽, 같은 날이면 일봉
        fun previousClose(symbol: String, day: String) = """
            SELECT c.close_raw FROM (
                (SELECT s.session_date AS day, s.close_raw::numeric AS close_raw, 1 AS priority FROM stock_daily s
                 WHERE s.symbol = $symbol AND s.feed = 'sip' AND s.session_date < $day
                 ORDER BY s.session_date DESC, s.id DESC LIMIT 1)
                UNION ALL
                (SELECT (m.bar_at AT TIME ZONE 'America/New_York')::date, m.close_price, 0 FROM minute_bar m
                 WHERE m.symbol = $symbol AND m.bar_at < (($day)::timestamp AT TIME ZONE 'America/New_York')
                 ORDER BY m.bar_at DESC LIMIT 1)
            ) c
            ORDER BY c.day DESC, c.priority DESC LIMIT 1
        """
    }
}
