package com.option.domain.model.repository

import com.option.domain.market.vo.SymbolGroup
import com.option.domain.model.calculator.ta.Grade
import com.option.domain.model.calculator.ta.TaRules
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import java.sql.Date
import java.sql.ResultSet
import java.time.LocalDate

// categories는 TaRules.CATEGORIES 순서
data class ScreenerJudged(val grade: Grade, val score: Double, val categories: List<Double?>)

data class ScreenerRow(
    val symbol: String,
    val name: String?,
    val group: SymbolGroup,
    val split: Boolean,
    val close: Double?,
    val current: ScreenerJudged,
    val prior: ScreenerJudged?,
)

data class DatedClose(val date: LocalDate, val close: Double)

// 전체 종목을 한 번에 읽는다. ta_score의 jsonb 열은 읽지 않는다
@Repository
class ScreenerQueryRepository(
    private val jdbcTemplate: JdbcTemplate,
) {
    // 점수 높은 순, 같으면 심볼 순
    fun findRows(publicationId: Long, priorPublicationId: Long?): List<ScreenerRow> {
        val priorColumns = if (priorPublicationId == null) "" else ", " + (listOf("grade", "score") + TaRules.CATEGORIES).joinToString { "p.$it AS prior_$it" }
        val priorJoin = if (priorPublicationId == null) "" else "LEFT JOIN ta_score p ON p.publication_id = ? AND p.symbol = t.symbol"
        val sql = """
            SELECT t.symbol, i.name, i.symbol_group, t.split, m.base_close, t.grade, t.score, ${TaRules.CATEGORIES.joinToString { "t.$it" }}$priorColumns
            FROM ta_score t
            JOIN instrument i ON i.symbol = t.symbol
            LEFT JOIN ticker_daily_metric m ON m.publication_id = t.publication_id AND m.symbol = t.symbol
            $priorJoin
            WHERE t.publication_id = ?
            ORDER BY t.score DESC, t.symbol
        """
        return jdbcTemplate.query(
            sql,
            { rs, _ ->
                ScreenerRow(
                    symbol = rs.getString("symbol"),
                    name = rs.getString("name"),
                    group = SymbolGroup.valueOf(rs.getString("symbol_group")),
                    split = rs.getBoolean("split"),
                    close = rs.getObject("base_close") as Double?,
                    current = judged(rs, ""),
                    prior = if (priorPublicationId == null || rs.getString("prior_grade") == null) null else judged(rs, "prior_"),
                )
            },
            *listOfNotNull(priorPublicationId, publicationId).toTypedArray(),
        )
    }

    // 발표 종목마다 기준일까지 최근 limit개 봉, 날짜 오름차순. (symbol, session_date) 인덱스로 종목당 최근 limit개 거래일만 반환한다
    // 유니크 제약이 없어 같은 날 행이 둘이면 나중 행만 쓴다. 0 이하, NaN, Infinity 종가는 없는 봉으로 본다
    fun findRecentCloses(publicationId: Long, base: LocalDate, limit: Int): Map<String, List<DatedClose>> = jdbcTemplate.query(
        """
        SELECT t.symbol, b.session_date, b.close_adj
        FROM ta_score t
        CROSS JOIN LATERAL (
            SELECT DISTINCT ON (s.session_date) s.session_date, s.close_adj
            FROM stock_daily s
            WHERE s.symbol = t.symbol AND s.session_date <= ?
                AND s.close_adj > 0 AND s.close_adj < 'Infinity'::float8
            ORDER BY s.session_date DESC, s.id DESC
            LIMIT ?
        ) b
        WHERE t.publication_id = ?
        ORDER BY t.symbol, b.session_date
        """,
        { rs, _ -> rs.getString("symbol") to DatedClose(rs.getDate("session_date").toLocalDate(), rs.getDouble("close_adj")) },
        Date.valueOf(base),
        limit,
        publicationId,
    ).groupBy({ it.first }, { it.second })

    private fun judged(rs: ResultSet, prefix: String) = ScreenerJudged(
        grade = Grade.valueOf(rs.getString("${prefix}grade")),
        score = rs.getDouble("${prefix}score"),
        categories = TaRules.CATEGORIES.map { rs.getObject("$prefix$it") as Double? },
    )
}
