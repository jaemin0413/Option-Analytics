package com.option.domain.market.repository

import com.option.global.common.setInstant
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.PreparedStatementSetter
import org.springframework.jdbc.core.RowMapper
import org.springframework.stereotype.Repository
import java.math.BigDecimal
import java.time.Instant
import java.time.OffsetDateTime

data class MinuteBarRow(
    val symbol: String,
    val barAt: Instant,
    val openPrice: BigDecimal,
    val highPrice: BigDecimal,
    val lowPrice: BigDecimal,
    val closePrice: BigDecimal,
    val volume: Long,
)

data class LatestMinuteBar(val symbol: String, val barAt: Instant, val closePrice: BigDecimal)

// 수집과 모의투자가 같이 쓰는 1분봉 저장소
@Repository
class MinuteBarJdbcRepository(private val jdbc: JdbcTemplate) {

    // shortcut: bar_at 단독 인덱스가 없어 MAX와 삭제가 전체를 훑는다. 분당 작업이 느려지면 (bar_at) 인덱스를 넣는다
    fun findMaxBarAt(): Instant? =
        jdbc.queryForObject("SELECT MAX(bar_at) FROM minute_bar", OffsetDateTime::class.java)?.toInstant()

    // 실제로 새로 들어간 행 수를 돌려준다
    fun insertAll(bars: List<MinuteBarRow>): Int = jdbc.batchUpdate(
        "INSERT INTO minute_bar (symbol, bar_at, open_price, high_price, low_price, close_price, volume) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT (symbol, bar_at) DO NOTHING",
        bars,
        1000,
    ) { ps, bar ->
        ps.setString(1, bar.symbol)
        ps.setInstant(2, bar.barAt)
        ps.setBigDecimal(3, bar.openPrice)
        ps.setBigDecimal(4, bar.highPrice)
        ps.setBigDecimal(5, bar.lowPrice)
        ps.setBigDecimal(6, bar.closePrice)
        ps.setLong(7, bar.volume)
    }.sumOf { it.sum() }

    fun findBars(symbol: String, from: Instant): List<MinuteBarRow> = jdbc.query(
        "SELECT symbol, bar_at, open_price, high_price, low_price, close_price, volume FROM minute_bar " +
            "WHERE symbol = ? AND bar_at >= ? ORDER BY bar_at ASC",
        PreparedStatementSetter {
            it.setString(1, symbol)
            it.setInstant(2, from)
        },
        RowMapper { rs, _ ->
            MinuteBarRow(
                rs.getString("symbol"),
                rs.getObject("bar_at", OffsetDateTime::class.java).toInstant(),
                rs.getBigDecimal("open_price"),
                rs.getBigDecimal("high_price"),
                rs.getBigDecimal("low_price"),
                rs.getBigDecimal("close_price"),
                rs.getLong("volume"),
            )
        },
    )

    // 미정산 주문이 남아 있으면 체결 후보와 그날의 첫 봉을 함께 보존한다
    fun deleteBefore(cutoff: Instant): Int = jdbc.update(
        """
        WITH pending AS (
            SELECT symbol, date_trunc('day', MIN(eligible_from), 'America/New_York') AS keep_from
            FROM trade_order WHERE status = 'OPEN' GROUP BY symbol
        )
        DELETE FROM minute_bar b WHERE b.bar_at < ?
          AND NOT EXISTS (SELECT 1 FROM pending p WHERE p.symbol = b.symbol AND b.bar_at >= p.keep_from)
        """,
        PreparedStatementSetter { it.setInstant(1, cutoff) },
    )

    fun findLatestCloses(symbols: Collection<String>): Map<String, LatestMinuteBar> {
        if (symbols.isEmpty()) return emptyMap()
        return jdbc.query(
            // 종목당 최신 한 행만 읽는다
            "SELECT s.symbol, b.bar_at, b.close_price FROM unnest(?::varchar[]) AS s(symbol) " +
                "CROSS JOIN LATERAL (SELECT m.bar_at, m.close_price FROM minute_bar m " +
                "WHERE m.symbol = s.symbol ORDER BY m.bar_at DESC LIMIT 1) b",
            PreparedStatementSetter { it.setArray(1, it.connection.createArrayOf("varchar", symbols.toTypedArray())) },
            RowMapper { rs, _ ->
                LatestMinuteBar(
                    rs.getString("symbol"),
                    rs.getObject("bar_at", OffsetDateTime::class.java).toInstant(),
                    rs.getBigDecimal("close_price"),
                )
            },
        ).associateBy { it.symbol }
    }
}
