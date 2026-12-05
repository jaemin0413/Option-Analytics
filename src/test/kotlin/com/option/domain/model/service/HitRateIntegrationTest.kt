package com.option.domain.model.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.option.domain.market.entity.Instrument
import com.option.domain.market.repository.InstrumentRepository
import com.option.domain.market.vo.SymbolGroup
import com.option.domain.model.calculator.ta.Grade
import com.option.domain.model.dto.response.HitRateResponse
import com.option.domain.model.entity.ForwardReturn
import com.option.domain.model.entity.Publication
import com.option.domain.model.entity.Score
import com.option.domain.model.repository.ForwardReturnBatchRepository
import com.option.domain.model.repository.PublicationRepository
import com.option.domain.model.repository.ScoreBatchRepository
import com.option.domain.model.vo.HitRateEvent
import com.option.domain.model.vo.HitRateMode
import com.option.domain.model.vo.HitRateState
import com.option.domain.model.vo.HitRateVerdict
import com.option.domain.model.vo.Horizon
import com.option.domain.model.vo.IvSource
import com.option.domain.model.vo.PublicationStatus
import com.option.domain.model.vo.ScoreSubjects
import com.option.domain.model.vo.Signal
import com.option.support.IntegrationTest
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.within
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import java.time.Instant
import java.time.LocalDate
import kotlin.math.abs
import kotlin.random.Random

class HitRateIntegrationTest : IntegrationTest() {
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var mockMvc: MockMvc
    @Autowired lateinit var objectMapper: ObjectMapper
    @Autowired lateinit var hitRateService: HitRateService
    @Autowired lateinit var instruments: InstrumentRepository
    @Autowired lateinit var publications: PublicationRepository
    @Autowired lateinit var forwardReturns: ForwardReturnBatchRepository
    @Autowired lateinit var scores: ScoreBatchRepository

    private val groups = mapOf(
        "SPY" to SymbolGroup.INDEX_ETF,
        "XLK" to SymbolGroup.SECTOR_ETF,
        "GLD" to SymbolGroup.OTHER_ETF,
        "AAA" to SymbolGroup.STOCK,
        "BBB" to SymbolGroup.STOCK,
        "CCC" to SymbolGroup.STOCK,
    )
    private val sessions = generateSequence(LocalDate.of(2026, 9, 1)) { it.plusDays(1) }
        .filter { it.dayOfWeek.value <= 5 }
        .take(30)
        .toList()

    @BeforeEach
    fun clean() {
        jdbc.execute("TRUNCATE ta_score, forward_return, score, ticker_daily_metric, publication, instrument RESTART IDENTITY CASCADE")
        hitRateService.clearCache()
        groups.forEach { (symbol, group) ->
            instruments.save(Instrument(symbol = symbol, name = symbol, symbolGroup = group, inSp500 = group == SymbolGroup.STOCK, asOfDate = sessions[0]))
        }
    }

    private fun publish(session: LocalDate, status: PublicationStatus = PublicationStatus.PUBLISHED): Long =
        publications.save(Publication(sessionDate = session, modelVersion = "test", status = status, publishedAt = Instant.EPOCH)).publicationId!!

    private fun taScore(
        publicationId: Long,
        symbol: String,
        score: Double,
        grade: Grade,
        valid: Int = 8,
        factor: Double = 1.0,
        split: Boolean = false,
        trend: Double? = null,
        votes: String = "{}",
    ) {
        jdbc.update(
            """
            INSERT INTO ta_score (publication_id, symbol, score, raw_score, factor, grade, valid_count, up_count, neutral_count,
                down_count, split, rules_version, calib_version, trend, events, votes, values, extras, created_at, updated_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, 0, 0, 0, ?, 'ta-rules-v1', 'calib-v1', ?, ?::jsonb, ?::jsonb, '{}'::jsonb, '{}'::jsonb, now(), now())
            """,
            publicationId, symbol, score, score / factor, factor, grade.name, valid, split, trend,
            if (factor < 1) """["CPI"]""" else "[]", votes,
        )
    }

    private fun metric(publicationId: Long, symbol: String, base: LocalDate, skew30: Double, skewPercentile: Double?, iv30: Double, iv60: Double) {
        jdbc.update(
            """
            INSERT INTO ticker_daily_metric (publication_id, symbol, base_session, target_session, week_target_session, gex_official,
                day_event, week_event, skew30, skew_percentile, iv30, iv60, created_at, updated_at)
            VALUES (?, ?, ?, ?, ?, false, false, false, ?, ?, ?, ?, now(), now())
            """,
            publicationId, symbol, base, base.plusDays(1), base.plusDays(4), skew30, skewPercentile, iv30, iv60,
        )
    }

    private fun gradeOf(score: Double, valid: Int): Grade = when {
        valid < 6 -> Grade.REFERENCE
        score >= 16.9 -> Grade.STRONG_UP
        score >= 6 -> Grade.UP
        score <= -16.9 -> Grade.STRONG_DOWN
        score <= -6 -> Grade.DOWN
        else -> Grade.NEUTRAL
    }

    // 6종목 30거래일. 등급, 계수, 엇갈림, 유효 수, 0 수익률이 골고루 섞이게 만든다
    private fun seedLive() {
        val random = Random(7)
        val returns = mutableListOf<ForwardReturn>()
        groups.keys.forEach { symbol ->
            sessions.forEachIndexed { i, session ->
                fun r(days: Int): Double? = if (i + days >= sessions.size) null else if (random.nextInt(10) == 0) 0.0 else random.nextDouble(-0.03, 0.03)
                returns += ForwardReturn(symbol = symbol, baseSession = session, r1 = r(1), r5 = r(5), r20 = r(20))
            }
        }
        forwardReturns.insertAll(returns)
        sessions.forEachIndexed { i, session ->
            val id = publish(session)
            groups.keys.forEach { symbol ->
                val score = random.nextDouble(-30.0, 30.0)
                val valid = listOf(5, 6, 7, 8, 8).random(random)
                val factor = if (i % 4 == 0) 0.8 else 1.0
                val vote = listOf(-1.0, -0.5, 0.0, 0.5, 1.0).random(random)
                taScore(id, symbol, score, gradeOf(score, valid), valid, factor, i % 3 == 0, score / 100, """{"ma": $vote, "atr": null}""")
            }
        }
    }

    private fun check(r: HitRateResponse) {
        assertThat(r.all).isEqualTo(r.scored + r.neutral + r.reference)
        assertThat(r.grades.sumOf { it.count }).isEqualTo(r.scored + r.neutral)
        val up = r.directions.up
        val down = r.directions.down
        assertThat(up.hits + (up.count - up.hits) + down.hits + (down.count - down.hits)).isEqualTo(r.scored)
        assertThat(up.hits + down.hits).isEqualTo(r.hits)
    }

    private fun get(
        horizon: Int = 5,
        mode: HitRateMode = HitRateMode.LIVE,
        group: SymbolGroup? = null,
        event: HitRateEvent? = null,
        valid: Int? = null,
        state: HitRateState? = null,
    ) = hitRateService.getHitRates(horizon, mode, group, event, valid, state)

    @Test
    fun `집계 검사 네 가지가 조건마다 맞고 그룹 합은 전체와 같다`() {
        seedLive()

        for (horizon in listOf(1, 5, 20)) {
            val total = get(horizon)
            assertThat(total.all).isPositive
            check(total)
            listOf(
                get(horizon, event = HitRateEvent.EXCLUDED),
                get(horizon, event = HitRateEvent.ONLY),
                get(horizon, valid = 8),
                get(horizon, state = HitRateState.SPLIT),
                get(horizon, state = HitRateState.ALIGNED),
            ).forEach { check(it) }

            val byGroup = SymbolGroup.entries.map { get(horizon, group = it) }
            byGroup.forEach { check(it) }
            assertThat(byGroup.sumOf { it.all }).isEqualTo(total.all)
            assertThat(byGroup.sumOf { it.scored }).isEqualTo(total.scored)
            assertThat(get(horizon, event = HitRateEvent.EXCLUDED).all + get(horizon, event = HitRateEvent.ONLY).all).isEqualTo(total.all)
        }

        val five = get()
        assertThat(five.until).isEqualTo(sessions[sessions.size - 6])
        assertThat(five.asOf).isEqualTo(sessions.last())
        assertThat(five.categories).hasSize(8)
        assertThat(five.indicators).hasSize(26)
        assertThat(five.experiments.map { it.id }).containsExactly("sentiment", "skew", "termContrarian", "termMomentum")
        assertThat(five.indicators.single { it.id == "ma" }.count).isPositive
        assertThat(five.indicators.single { it.id == "atr" }.displayOnly).isTrue
        assertThat(five.experiments.single { it.id == "skew" }.unavailable).isFalse
        assertThat(get(mode = HitRateMode.BACKTEST).experiments.single { it.id == "skew" }.unavailable).isTrue
        assertThat(five.quintiles.sumOf { it.count }).isEqualTo(five.scored + five.neutral)
    }

    @Test
    fun `다른 calib 버전 행은 표본에서 빠진다`() {
        seedLive()
        val before = get().all

        jdbc.update("UPDATE ta_score SET calib_version = 'calib-old' WHERE symbol = 'AAA'")
        hitRateService.clearCache()

        // AAA는 30일 중 5일 수익률이 아직 없어 25행이 센 표본이었다
        assertThat(before - get().all).isEqualTo(25)
    }

    @Test
    fun `손으로 센 하루치 표본과 같다`() {
        val day = sessions[1]
        forwardReturns.insertAll(
            listOf(
                ForwardReturn(symbol = "AAA", baseSession = sessions[0], r1 = 0.01, r5 = null, r20 = null),
                ForwardReturn(symbol = "BBB", baseSession = sessions[0], r1 = -0.005, r5 = null, r20 = null),
                ForwardReturn(symbol = "AAA", baseSession = day, r1 = 0.0, r5 = 0.02, r20 = null),
                ForwardReturn(symbol = "BBB", baseSession = day, r1 = 0.0, r5 = 0.01, r20 = null),
                ForwardReturn(symbol = "CCC", baseSession = day, r1 = 0.0, r5 = -0.01, r20 = null),
                ForwardReturn(symbol = "SPY", baseSession = day, r1 = 0.0, r5 = 0.03, r20 = null),
                ForwardReturn(symbol = "XLK", baseSession = sessions[2], r1 = null, r5 = null, r20 = null),
            ),
        )
        val id = publish(day)
        taScore(id, "AAA", 10.0, Grade.UP, trend = 0.2)
        taScore(id, "BBB", -8.0, Grade.DOWN, trend = -0.4)
        taScore(id, "CCC", 2.0, Grade.NEUTRAL)
        taScore(id, "SPY", 30.0, Grade.REFERENCE, valid = 5)
        // 옵션 실험 입력. AAA는 스큐가 높아 하락 쪽, 기간구조가 1.2라 역발상은 상승 쪽이다
        metric(id, "AAA", day, skew30 = 0.05, skewPercentile = 95.0, iv30 = 0.3, iv60 = 0.25)
        metric(id, "SPY", day, skew30 = 0.038, skewPercentile = null, iv30 = 0.188, iv60 = 0.2)
        // 백테스트 행은 실채점에 섞이지 않는다
        taScore(publish(day, PublicationStatus.BACKFILL), "AAA", -20.0, Grade.STRONG_DOWN)

        val r = get()
        assertThat(listOf(r.all, r.scored, r.hits, r.neutral, r.reference)).containsExactly(4, 2, 1, 1, 1)
        assertThat(r.rate).isEqualTo(50.0)
        // 둘 다 올랐다. 전일 방향과 추세 범주는 AAA만 상승 쪽이라 AAA만 맞다
        assertThat(r.baseline).isEqualTo(100.0)
        assertThat(r.prior).isEqualTo(50.0)
        assertThat(r.trend).isEqualTo(50.0)
        assertThat(r.directions.up.rate).isEqualTo(100.0)
        assertThat(r.directions.down.rate).isEqualTo(0.0)
        assertThat(r.verdict).isEqualTo(HitRateVerdict.EARLY)
        assertThat(r.tradingDays).isEqualTo(1)
        assertThat(r.asOf).isEqualTo(sessions[2])
        assertThat(r.since).isEqualTo(day)
        assertThat(r.gradeVerdict).isEqualTo(HitRateVerdict.EMPTY)
        assertThat(r.grades.single { it.id == Grade.NEUTRAL }.hits).isNull()
        assertThat(abs(r.grades.single { it.id == Grade.UP }.value!! - 2.0)).isLessThan(1e-9)
        val skew = r.experiments.single { it.id == "skew" }
        assertThat(listOf(skew.count, skew.rate, skew.baseline)).containsExactly(1, 0.0, 100.0)
        assertThat(skew.spyValue!!).isCloseTo(3.8, within(1e-9))
        val contrarian = r.experiments.single { it.id == "termContrarian" }
        assertThat(listOf(contrarian.count, contrarian.rate)).containsExactly(1, 100.0)
        assertThat(r.experiments.single { it.id == "termMomentum" }.rate).isEqualTo(0.0)
        assertThat(contrarian.spyValue!!).isCloseTo(0.94, within(1e-9))

        val backtest = get(mode = HitRateMode.BACKTEST)
        assertThat(listOf(backtest.all, backtest.scored, backtest.hits)).containsExactly(1, 1, 0)
        assertThat(backtest.maxPain).isNull()
        assertThat(backtest.categories.single { it.id == "positioning" }.unavailable).isTrue

        val empty = get(group = SymbolGroup.OTHER_ETF)
        assertThat(empty.verdict).isEqualTo(HitRateVerdict.PENDING)
        assertThat(listOf(empty.asOf, empty.since, empty.until, empty.rate)).containsOnlyNulls()
        assertThat(empty.ranges.day.count).isZero()
        assertThat(empty.maxPain!!.count).isZero()
    }

    @Test
    fun `범위 카드는 공용 채점 행만 세고 일정 조건을 score 표의 일정 여부로 건다`() {
        val day = sessions[0]
        val target = sessions[1]
        fun range(symbol: String, hit: Boolean, event: Boolean, userId: Long? = null) = Score(
            publicationId = 1, userId = userId, symbol = symbol, symbolGroup = groups.getValue(symbol), subject = ScoreSubjects.EXPECTED_MOVE,
            horizon = Horizon.NEXT_DAY, ivSource = IvSource.PROVIDER, baseSession = day, targetSession = target, issuedWeekday = 1,
            prediction = Signal.IN_RANGE, eventDay = event, actualReturn = 0.01, hit = hit, width = 0.02,
        )
        scores.insertAll(
            listOf(
                range("AAA", hit = true, event = false),
                range("BBB", hit = false, event = true),
                range("CCC", hit = true, event = false, userId = 1),
            ),
        )

        val all = get().ranges.day
        assertThat(all.count).isEqualTo(2)
        assertThat(all.rate).isEqualTo(50.0)
        assertThat(all.width).isEqualTo(2.0)
        assertThat(all.since).isEqualTo(target)
        assertThat(get(event = HitRateEvent.EXCLUDED).ranges.day.rate).isEqualTo(100.0)
        assertThat(get(event = HitRateEvent.ONLY).ranges.day.count).isEqualTo(1)
        assertThat(get(mode = HitRateMode.BACKTEST).ranges.day.count).isZero()
    }

    @Test
    fun `같은 조건과 기준 시점이면 캐시한 응답을 주고 비우면 다시 계산한다`() {
        seedLive()
        // SPY 현재값만 요청마다 붙이고 나머지는 캐시한 응답을 그대로 쓴다
        val first = get()
        assertThat(get().grades).isSameAs(first.grades)
        assertThat(get(horizon = 1).grades).isNotSameAs(first.grades)

        hitRateService.clearCache()
        val again = get()
        assertThat(again.grades).isNotSameAs(first.grades)
        assertThat(again).isEqualTo(first)

        // 같은 키가 동시에 오면 한 번만 계산해 모두 같은 응답을 받는다
        hitRateService.clearCache()
        val pool = java.util.concurrent.Executors.newFixedThreadPool(4)
        val results = (1..4).map { pool.submit<HitRateResponse> { get(horizon = 20) } }.map { it.get() }
        pool.shutdown()
        assertThat(results).allMatch { it.grades === results[0].grades }
    }

    @Test
    fun `표에 없는 조건은 400 C001이고 조건을 빼면 기본값으로 준다`() {
        listOf("horizon=2", "horizon=abc", "mode=live", "group=ETF", "event=ALL", "valid=5", "state=MIXED").forEach { query ->
            mockMvc.get("/api/hit-rates?$query").andExpect {
                status { isBadRequest() }
                jsonPath("$.error.code") { value("C001") }
            }
        }
        val body = mockMvc.get("/api/hit-rates?horizon=5&group=STOCK&state=SPLIT")
            .andExpect { status { isOk() } }
            .andReturn().response.contentAsString
        val data = objectMapper.readTree(body)["data"]
        assertThat(data["verdict"].asText()).isEqualTo("PENDING")
        assertThat(data.has("asOf")).isTrue
        assertThat(data["grades"].map { it["id"].asText() }).containsExactly("STRONG_DOWN", "DOWN", "NEUTRAL", "UP", "STRONG_UP")
        assertThat(data["ranges"]["week"].has("rvWidth")).isTrue
        mockMvc.get("/api/hit-rates/daily?subject=x").andExpect { status { isNotFound() } }
    }
}
