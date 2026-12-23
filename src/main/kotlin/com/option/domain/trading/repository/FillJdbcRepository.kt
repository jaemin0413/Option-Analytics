package com.option.domain.trading.repository

import com.option.domain.trading.vo.LedgerEventType
import com.option.domain.trading.vo.OrderSide
import com.option.domain.trading.vo.SignalType
import com.option.global.common.setInstant
import com.option.global.common.setLongOrNull
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.PreparedStatementSetter
import org.springframework.jdbc.core.RowMapper
import org.springframework.stereotype.Repository
import java.math.BigDecimal
import java.time.Instant

data class FillableOrder(
    val id: Long,
    val accountId: Long,
    val symbol: String,
    val side: OrderSide,
    val amountCents: Long?,
    val quantity: BigDecimal?,
    val barAt: Instant,
    val openPrice: BigDecimal,
    val dayOpen: BigDecimal,
    val previousClose: Double?,
    val publicationId: Long?,
    val grade: String?,
    val acceptedAt: Instant,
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

data class PositionChange(val bought: BigDecimal = BigDecimal.ZERO, val sold: BigDecimal = BigDecimal.ZERO)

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
    val amountCents: Long?,
    val quantity: BigDecimal?,
)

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
        SELECT o.id, o.account_id, o.symbol, o.side, o.amount_cents, o.quantity,
               bar.bar_at, bar.open_price, opening.day_open, prev.close_raw, pub.publication_id, t.grade, o.accepted_at
        FROM trade_order o
        CROSS JOIN LATERAL (
            SELECT b.bar_at, b.open_price FROM minute_bar b
            WHERE b.symbol = o.symbol AND b.bar_at >= o.eligible_from AND b.bar_at <= ?
            ORDER BY b.bar_at LIMIT 1
        ) bar
        CROSS JOIN LATERAL (
            SELECT f.open_price AS day_open FROM minute_bar f
            WHERE f.symbol = o.symbol AND f.bar_at <= bar.bar_at
              AND f.bar_at >= (((bar.bar_at AT TIME ZONE 'America/New_York')::date)::timestamp AT TIME ZONE 'America/New_York')
            ORDER BY f.bar_at LIMIT 1
        ) opening
        LEFT JOIN LATERAL (
            SELECT s.close_raw FROM stock_daily s
            WHERE s.symbol = o.symbol AND s.feed = 'sip' AND s.session_date < (bar.bar_at AT TIME ZONE 'America/New_York')::date
            ORDER BY s.session_date DESC, s.id DESC LIMIT 1
        ) prev ON true
        LEFT JOIN LATERAL (
            SELECT p.publication_id FROM publication p
            WHERE p.status = 'PUBLISHED' AND p.published_at <= o.accepted_at
            ORDER BY p.session_date DESC, p.publication_id DESC LIMIT 1
        ) pub ON true
        LEFT JOIN ta_score t ON t.publication_id = pub.publication_id AND t.symbol = o.symbol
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
                barAt = rs.instant("bar_at")!!,
                openPrice = rs.getBigDecimal("open_price"),
                dayOpen = rs.getBigDecimal("day_open"),
                previousClose = rs.getObject("close_raw") as Double?,
                publicationId = rs.getObject("publication_id") as Long?,
                grade = rs.getString("grade"),
                acceptedAt = rs.instant("accepted_at")!!,
            )
        },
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

    fun markZeroFill(orderIds: List<Long>, closedAt: Instant) {
        jdbc.batchExactlyOne(
            "UPDATE trade_order SET status = 'REJECTED', reject_reason = 'ZERO_FILL', closed_at = ? WHERE id = ? AND status = 'OPEN'",
            orderIds,
        ) {
            setInstant(1, closedAt)
            setLong(2, it)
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
            setBigDecimal(5, change.sold)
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
        "UPDATE trade_order SET status = 'EXPIRED', closed_at = ? " +
            "WHERE account_id = ? AND status = 'OPEN' AND eligible_from <= ? " +
            // 체결할 분봉이 있는 주문은 만료시키지 않는다
            "AND NOT EXISTS (SELECT 1 FROM minute_bar b WHERE b.symbol = trade_order.symbol " +
            "AND b.bar_at >= trade_order.eligible_from AND b.bar_at <= ?) " +
            "RETURNING id, account_id, symbol, side, amount_cents, quantity",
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
                amountCents = rs.getObject("amount_cents") as Long?,
                quantity = rs.getBigDecimal("quantity"),
            )
        },
    )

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
}
