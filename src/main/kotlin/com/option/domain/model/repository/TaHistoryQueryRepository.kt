package com.option.domain.model.repository

import com.option.domain.model.calculator.ta.Grade
import com.option.domain.model.vo.HitRateMode
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import java.sql.Date
import java.time.LocalDate

// 그날 발표 때 저장한 판단과 차트 렌즈 값
data class StoredDay(
    val session: LocalDate,
    val source: HitRateMode,
    val grade: Grade,
    val score: Double,
    val pcrRank: Double?,
    val ivRank: Double?,
    val sentiment: Double?,
    val breadth: Double?,
)

// 수익률이 채워진 지난 판단. ret은 비율이다
data class ScoredJudgment(
    val baseSession: LocalDate,
    val grade: Grade,
    val score: Double,
    val ret: Double,
)

@Repository
class TaHistoryQueryRepository(
    private val jdbcTemplate: JdbcTemplate,
) {
    // 날짜마다 한 행. 같은 날 실채점과 백테스트가 둘 다 있으면 실채점, 같은 종류끼리는 나중 발표를 쓴다
    fun findStored(symbol: String, from: LocalDate, to: LocalDate): List<StoredDay> = jdbcTemplate.query(
        """
        SELECT DISTINCT ON (p.session_date) p.session_date, p.status, t.grade, t.score,
               (t.values ->> 'pcr')::float8 AS pcr_rank, (t.values ->> 'iv')::float8 AS iv_rank,
               (t.values ->> 'sentiment')::float8 AS sentiment, (t.values ->> 'breadth')::float8 AS breadth
        FROM ta_score t
        JOIN publication p ON p.publication_id = t.publication_id
        WHERE t.symbol = ? AND p.session_date BETWEEN ? AND ? AND p.status IN ('PUBLISHED', 'BACKFILL')
        ORDER BY p.session_date, CASE WHEN p.status = 'PUBLISHED' THEN 0 ELSE 1 END, p.publication_id DESC
        """,
        { rs, _ ->
            StoredDay(
                session = rs.getDate("session_date").toLocalDate(),
                source = if (rs.getString("status") == "PUBLISHED") HitRateMode.LIVE else HitRateMode.BACKTEST,
                grade = Grade.valueOf(rs.getString("grade")),
                score = rs.getDouble("score"),
                pcrRank = rs.getObject("pcr_rank") as Double?,
                ivRank = rs.getObject("iv_rank") as Double?,
                sentiment = rs.getObject("sentiment") as Double?,
                breadth = rs.getObject("breadth") as Double?,
            )
        },
        symbol,
        Date.valueOf(from),
        Date.valueOf(to),
    )

    // until까지 실채점 판단 중 수익률이 채워진 가장 최근 것. 1일은 r1, 5일은 r5를 본다
    fun findLatestScored(symbol: String, fiveDay: Boolean, until: LocalDate): ScoredJudgment? {
        val column = if (fiveDay) "r5" else "r1"
        return jdbcTemplate.query(
            """
            SELECT p.session_date, t.grade, t.score, f.$column AS ret
            FROM ta_score t
            JOIN publication p ON p.publication_id = t.publication_id
            JOIN forward_return f ON f.symbol = t.symbol AND f.base_session = p.session_date
            WHERE t.symbol = ? AND p.status = 'PUBLISHED' AND p.session_date <= ? AND f.$column IS NOT NULL
            ORDER BY p.session_date DESC, p.publication_id DESC
            LIMIT 1
            """,
            { rs, _ ->
                ScoredJudgment(
                    baseSession = rs.getDate("session_date").toLocalDate(),
                    grade = Grade.valueOf(rs.getString("grade")),
                    score = rs.getDouble("score"),
                    ret = rs.getDouble("ret"),
                )
            },
            symbol,
            Date.valueOf(until),
        ).firstOrNull()
    }
}
