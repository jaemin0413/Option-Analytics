package com.option.domain.trading.repository

import com.option.domain.market.repository.MinuteBarJdbcRepository
import com.option.domain.market.util.MarketTime
import com.option.domain.trading.vo.SignalType
import com.option.global.common.setInstant
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.PreparedStatementSetter
import org.springframework.jdbc.core.RowMapper
import org.springframework.stereotype.Repository
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate

data class ReportLot(
    val symbol: String,
    val signal: SignalType,
    val costCents: Long,
    val remainingQuantity: BigDecimal,
    val remainingCostCents: Long,
    val realizedCents: Long,
)

data class SellStat(val signal: SignalType, val sellCount: Int, val evaluatedCount: Int, val avgForwardR5: Double?)

data class DailyClose(val price: BigDecimal, val sessionDate: LocalDate)

// barAt이 null이면 일봉 종가다
data class LatestPrice(val price: BigDecimal, val barAt: Instant?)

// 시그널 리포트와 시세 조회
@Repository
class TradingReportJdbcRepository(
    private val jdbc: JdbcTemplate,
    private val minuteBars: MinuteBarJdbcRepository,
) {
    fun existsAccount(accountId: Long): Boolean =
        jdbc.queryForList("SELECT account_id FROM trading_account WHERE account_id = ?", accountId).isNotEmpty()

    fun findLots(accountId: Long): List<ReportLot> = jdbc.query(
        "SELECT symbol, signal, cost_cents, remaining_quantity, remaining_cost_cents, realized_cents FROM trade_lot WHERE account_id = ?",
        RowMapper { rs, _ ->
            ReportLot(
                symbol = rs.getString("symbol"),
                signal = SignalType.valueOf(rs.getString("signal")),
                costCents = rs.getLong("cost_cents"),
                remainingQuantity = rs.getBigDecimal("remaining_quantity"),
                remainingCostCents = rs.getLong("remaining_cost_cents"),
                realizedCents = rs.getLong("realized_cents"),
            )
        },
        accountId,
    )

    // 종목별 남은 lot의 원가
    fun findRemainingCosts(accountId: Long): Map<String, Long> = jdbc.query(
        "SELECT symbol, SUM(remaining_cost_cents) AS cost FROM trade_lot WHERE account_id = ? AND remaining_quantity > 0 GROUP BY symbol",
        RowMapper { rs, _ -> rs.getString("symbol") to rs.getLong("cost") },
        accountId,
    ).toMap()

    // 분봉 종가를 쓰되 일봉보다 이른 날짜면 일봉 종가를 쓴다. 둘 다 없는 종목은 빠진다
    fun findLatestPrices(symbols: Collection<String>): Map<String, LatestPrice> {
        val daily = findLatestDailyCloses(symbols)
        val bars = minuteBars.findLatestCloses(symbols)
        val dailyPrices = daily.mapValues { LatestPrice(it.value.price, null) }
        return dailyPrices + bars
            .filter { (symbol, bar) -> daily[symbol]?.let { !bar.barAt.atZone(MarketTime.ET).toLocalDate().isBefore(it.sessionDate) } ?: true }
            .mapValues { LatestPrice(it.value.closePrice, it.value.barAt) }
    }

    private fun findLatestDailyCloses(symbols: Collection<String>): Map<String, DailyClose> {
        if (symbols.isEmpty()) return emptyMap()
        return jdbc.query(
            "SELECT s.symbol, d.close_raw, d.session_date FROM unnest(?::varchar[]) AS s(symbol) " +
                "CROSS JOIN LATERAL (SELECT t.close_raw, t.session_date FROM stock_daily t " +
                "WHERE t.symbol = s.symbol AND t.feed = 'sip' ORDER BY t.session_date DESC, t.id DESC LIMIT 1) d",
            PreparedStatementSetter { it.setArray(1, it.connection.createArrayOf("varchar", symbols.toTypedArray())) },
            RowMapper { rs, _ ->
                rs.getString("symbol") to DailyClose(rs.getBigDecimal("close_raw"), rs.getObject("session_date", LocalDate::class.java))
            },
        ).toMap()
    }

    fun findSellStats(accountId: Long): List<SellStat> = jdbc.query(
        """
        SELECT o.signal,
               COUNT(*) AS sell_count,
               COUNT(fr.r5) AS evaluated_count,
               AVG(fr.r5) AS avg_forward_r5
        FROM trade_order o
        LEFT JOIN publication p ON p.publication_id = o.publication_id
        LEFT JOIN forward_return fr ON fr.symbol = o.symbol AND fr.base_session = p.session_date
        WHERE o.account_id = ? AND o.side = 'SELL' AND o.status = 'FILLED' AND o.signal IS NOT NULL
        GROUP BY o.signal
        """,
        RowMapper { rs, _ ->
            SellStat(
                signal = SignalType.valueOf(rs.getString("signal")),
                sellCount = rs.getInt("sell_count"),
                evaluatedCount = rs.getInt("evaluated_count"),
                avgForwardR5 = rs.getObject("avg_forward_r5") as Double?,
            )
        },
        accountId,
    )

    // 최신 발표의 ID와 그 종목 등급. 발표가 없으면 둘 다 null
    fun findLatestGrade(symbol: String, asOf: Instant): Pair<Long?, String?> = jdbc.query(
        """
        SELECT p.publication_id, t.grade
        FROM publication p
        LEFT JOIN ta_score t ON t.publication_id = p.publication_id AND t.symbol = ?
        WHERE p.status = 'PUBLISHED' AND p.published_at <= ?
        ORDER BY p.session_date DESC, p.publication_id DESC
        LIMIT 1
        """,
        PreparedStatementSetter {
            it.setString(1, symbol)
            it.setInstant(2, asOf)
        },
        RowMapper { rs, _ -> (rs.getObject("publication_id") as Long?) to rs.getString("grade") },
    ).firstOrNull() ?: (null to null)
}
