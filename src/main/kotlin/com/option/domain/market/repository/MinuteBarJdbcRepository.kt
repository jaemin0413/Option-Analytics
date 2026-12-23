package com.option.domain.market.repository

import com.option.global.common.setInstant
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.PreparedStatementSetter
import org.springframework.jdbc.core.RowMapper
import org.springframework.stereotype.Repository
import java.math.BigDecimal
import java.time.Instant
import java.time.OffsetDateTime

data class MinuteBarRow(val symbol: String, val barAt: Instant, val openPrice: BigDecimal, val closePrice: BigDecimal)

data class LatestMinuteBar(val symbol: String, val barAt: Instant, val closePrice: BigDecimal)

// 수집과 모의투자가 같이 쓰는 1분봉 저장소
@Repository
class MinuteBarJdbcRepository(private val jdbc: JdbcTemplate) {

    // shortcut: bar_at 단독 인덱스가 없어 MAX와 삭제가 전체를 훑는다. 분당 작업이 느려지면 (bar_at) 인덱스를 넣는다
    fun findMaxBarAt(): Instant? =
        jdbc.queryForObject("SELECT MAX(bar_at) FROM minute_bar", OffsetDateTime::class.java)?.toInstant()

    // 실제로 새로 들어간 행 수를 돌려준다
    fun insertAll(bars: List<MinuteBarRow>): Int = jdbc.batchUpdate(
        "INSERT INTO minute_bar (symbol, bar_at, open_price, close_price) VALUES (?, ?, ?, ?) ON CONFLICT (symbol, bar_at) DO NOTHING",
        bars,
        1000,
    ) { ps, bar ->
        ps.setString(1, bar.symbol)
        ps.setInstant(2, bar.barAt)
        ps.setBigDecimal(3, bar.openPrice)
        ps.setBigDecimal(4, bar.closePrice)
    }.sumOf { it.sum() }

    fun deleteBefore(cutoff: Instant): Int =
        jdbc.update("DELETE FROM minute_bar WHERE bar_at < ?", PreparedStatementSetter { it.setInstant(1, cutoff) })

    fun findLatestCloses(symbols: Collection<String>): Map<String, LatestMinuteBar> {
        if (symbols.isEmpty()) return emptyMap()
        return jdbc.query(
            "SELECT DISTINCT ON (symbol) symbol, bar_at, close_price FROM minute_bar WHERE symbol = ANY (?) ORDER BY symbol, bar_at DESC",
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
