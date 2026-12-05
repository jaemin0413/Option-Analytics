package com.option.domain.model.repository

import com.option.domain.model.calculator.HitRateSample
import com.option.domain.model.calculator.ta.Grade
import com.option.domain.model.calculator.ta.TaRules
import com.option.domain.model.vo.HitRateFilter
import com.option.domain.model.vo.HitRateEvent
import com.option.domain.model.vo.HitRateMode
import com.option.domain.model.vo.HitRateState
import com.option.domain.model.vo.Horizon
import com.option.domain.model.vo.IvSource
import com.option.domain.model.vo.PublicationStatus
import com.option.domain.model.vo.ScoreSubjects
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowCallbackHandler
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.time.LocalDate

// 범위와 맥스페인 카드용 score 표 집계 한 줄. 적중률, 폭, 거리는 퍼센트다
data class HitRateCard(
    val subject: String,
    val horizon: Horizon,
    val since: LocalDate,
    val until: LocalDate,
    val count: Int,
    val rate: Double?,
    val width: Double?,
    val distance: Double?,
)

@Repository
class HitRateQueryRepository(
    private val jdbcTemplate: JdbcTemplate,
) {
    // 채점이 끝난 마지막 세션. 일봉 수집 직후 수익률 표를 다시 쌓으니 수익률 표의 마지막 기준일이다
    fun findLastScoredSession(): LocalDate? =
        jdbcTemplate.queryForObject("SELECT MAX(base_session) FROM forward_return", LocalDate::class.java)

    // 조건에 맞는 TA 점수 행을 기준일 순서로 하나씩 넘긴다. 수익률이 아직 없는 행은 뺀다
    // 백테스트는 수십만 행이라 한꺼번에 받지 않고 나눠 받는다. 읽기 트랜잭션 안이어야 드라이버가 나눠 받는다
    fun forEachSample(filter: HitRateFilter, action: (HitRateSample) -> Unit) {
        // 기간은 서비스에서 1, 5, 20만 통과한다
        val ret = "f.r${filter.horizon}"
        val status = if (filter.mode == HitRateMode.LIVE) PublicationStatus.PUBLISHED else PublicationStatus.BACKFILL
        val conditions = mutableListOf("p.status = ?", "t.calib_version = ?", "$ret IS NOT NULL")
        // 지금 calib 버전 행만 센다. 다른 버전 행이 섞이면 한 규칙의 성적이 아니다
        val args = mutableListOf<Any>(status.name, TaRules.CALIBRATION_VERSION)
        if (filter.group != null) {
            conditions += "i.symbol_group = ?"
            args += filter.group.name
        }
        // 일정은 점수에 계수가 걸렸는지로 거른다. 기준일 다음 거래일부터 5거래일 창이다
        when (filter.event) {
            HitRateEvent.EXCLUDED -> conditions += "t.factor = 1"
            HitRateEvent.ONLY -> conditions += "t.factor < 1"
            null -> {}
        }
        if (filter.valid != null) {
            conditions += "t.valid_count = ?"
            args += filter.valid
        }
        when (filter.state) {
            HitRateState.SPLIT -> conditions += "t.split"
            HitRateState.ALIGNED -> conditions += "NOT t.split"
            null -> {}
        }
        // 옵션 실험 입력은 실채점에만 있다. 백테스트는 그 실험이 평가 불가라 조인을 건너뛴다
        var options = "NULL::float8 AS skew_percentile, NULL::float8 AS term_ratio"
        var optionsJoin = ""
        if (filter.mode == HitRateMode.LIVE) {
            options = "m.skew_percentile, m.iv30 / NULLIF(m.iv60, 0) AS term_ratio"
            optionsJoin = "LEFT JOIN ticker_daily_metric m ON m.publication_id = t.publication_id AND m.symbol = t.symbol"
        }
        val categories = TaRules.CATEGORIES.joinToString(", ") { "t.$it" }
        val votes = TaRules.INDICATORS.joinToString(", ") { "(t.votes ->> '$it')::float8 AS \"vote_$it\"" }
        val sql = """
            WITH f AS (
                SELECT symbol, base_session, r1, r5, r20,
                       LAG(r1) OVER (PARTITION BY symbol ORDER BY base_session) AS prev_ret
                FROM forward_return
            )
            SELECT p.session_date, t.grade, t.score, t.raw_score, $ret AS ret, f.prev_ret,
                   (t.values ->> 'sentiment')::float8 AS fear_greed, $options,
                   (t.events @> '["FOMC"]' OR t.events @> '["EARNINGS"]') AS earnings_or_fomc,
                   $categories, $votes
            FROM ta_score t
            JOIN publication p ON p.publication_id = t.publication_id
            JOIN instrument i ON i.symbol = t.symbol
            JOIN f ON f.symbol = t.symbol AND f.base_session = p.session_date
            $optionsJoin
            WHERE ${conditions.joinToString(" AND ")}
            ORDER BY p.session_date
        """
        jdbcTemplate.query(
            { connection ->
                val statement = connection.prepareStatement(sql)
                statement.fetchSize = FETCH_SIZE
                args.forEachIndexed { i, arg -> statement.setObject(i + 1, arg) }
                statement
            },
            RowCallbackHandler { rs -> action(toSample(rs)) },
        )
    }

    // 다음 거래일 범위, 주간 범위, 주간 만기 맥스페인 거리. 공개 집계라 판단 기록 채점 행은 보지 않는다
    // 일정은 score.event_day로 거른다. 그 범위의 채점 구간 안에 일정이 있었는지라서 TA 점수의 5거래일 창과 정의가 다르다
    // shortcut: 유효 수와 엇갈림은 안 거른다, 옛 score 표에 TA 열이 없어서다. 거르기로 하면 ta_score와 조인한다
    fun findCards(filter: HitRateFilter): List<HitRateCard> {
        val source = if (filter.mode == HitRateMode.LIVE) IvSource.PROVIDER else IvSource.BACKFILL
        val subjects = listOf(
            ScoreSubjects.EXPECTED_MOVE,
            ScoreSubjects.RV_RANGE,
            ScoreSubjects.MAXPAIN,
            ScoreSubjects.MAXPAIN_BASE_SPOT,
            ScoreSubjects.MAXPAIN_BASE_STRIKE,
        )
        val args = mutableListOf<Any>(source.name)
        args.addAll(subjects)
        val conditions = mutableListOf("user_id IS NULL", "iv_source = ?", "subject IN (${subjects.joinToString { "?" }})")
        conditions += "(width IS NOT NULL OR distance IS NOT NULL)"
        if (filter.group != null) {
            conditions += "symbol_group = ?"
            args += filter.group.name
        }
        when (filter.event) {
            HitRateEvent.EXCLUDED -> conditions += "NOT event_day"
            HitRateEvent.ONLY -> conditions += "event_day"
            null -> {}
        }
        return jdbcTemplate.query(
            """
            SELECT subject, horizon, MIN(target_session) AS since, MAX(target_session) AS until, COUNT(*) AS n,
                   (100.0 * COUNT(*) FILTER (WHERE hit) / COUNT(*))::float8 AS rate,
                   AVG(width) * 100 AS width, AVG(distance) * 100 AS distance
            FROM score
            WHERE ${conditions.joinToString(" AND ")}
            GROUP BY subject, horizon
            """,
            { rs, _ ->
                HitRateCard(
                    subject = rs.getString("subject"),
                    horizon = Horizon.valueOf(rs.getString("horizon")),
                    since = rs.getDate("since").toLocalDate(),
                    until = rs.getDate("until").toLocalDate(),
                    count = rs.getInt("n"),
                    rate = rs.getObject("rate") as Double?,
                    width = rs.getObject("width") as Double?,
                    distance = rs.getObject("distance") as Double?,
                )
            },
            *args.toTypedArray(),
        )
    }

    // 발표 하나의 SPY 실험 입력값. 키는 실험 id다
    fun findSpyValues(publicationId: Long): Map<String, Double?> {
        val rows = jdbcTemplate.query(
            """
            SELECT (t.values ->> 'sentiment')::float8 AS sentiment, m.skew30 * 100 AS skew,
                   m.iv30 / NULLIF(m.iv60, 0) AS term
            FROM publication p
            LEFT JOIN ta_score t ON t.publication_id = p.publication_id AND t.symbol = 'SPY'
            LEFT JOIN ticker_daily_metric m ON m.publication_id = p.publication_id AND m.symbol = 'SPY'
            WHERE p.publication_id = ?
            """,
            { rs, _ ->
                val term = rs.getObject("term") as Double?
                mapOf(
                    "sentiment" to rs.getObject("sentiment") as Double?,
                    "skew" to rs.getObject("skew") as Double?,
                    "termContrarian" to term,
                    "termMomentum" to term,
                )
            },
            publicationId,
        )
        return rows.firstOrNull() ?: emptyMap()
    }

    private fun toSample(rs: ResultSet) = HitRateSample(
        session = rs.getDate("session_date").toLocalDate(),
        grade = Grade.valueOf(rs.getString("grade")),
        score = rs.getDouble("score"),
        raw = rs.getDouble("raw_score"),
        ret = rs.getDouble("ret"),
        prevRet = rs.getObject("prev_ret") as Double?,
        fearGreed = rs.getObject("fear_greed") as Double?,
        skewPercentile = rs.getObject("skew_percentile") as Double?,
        termRatio = rs.getObject("term_ratio") as Double?,
        earningsOrFomc = rs.getBoolean("earnings_or_fomc"),
        categories = TaRules.CATEGORIES.map { rs.getObject(it) as Double? },
        votes = VOTE_COLUMNS.map { rs.getObject(it) as Double? },
    )

    companion object {
        private const val FETCH_SIZE = 2000
        private val VOTE_COLUMNS = TaRules.INDICATORS.map { "vote_$it" }
    }
}
