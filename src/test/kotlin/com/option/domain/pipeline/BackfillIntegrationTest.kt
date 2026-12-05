package com.option.domain.pipeline

import com.option.domain.collection.service.BackfillWindow
import com.option.domain.collection.service.JobRunner
import com.option.domain.market.entity.EventCalendar
import com.option.domain.market.entity.MacroDaily
import com.option.domain.market.entity.MarketSession
import com.option.domain.market.entity.StockDaily
import com.option.domain.market.repository.EventCalendarRepository
import com.option.domain.market.repository.MacroDailyRepository
import com.option.domain.market.repository.MarketSessionRepository
import com.option.domain.market.repository.OptionDailyRepository
import com.option.domain.market.repository.StockDailyRepository
import com.option.domain.market.vo.EventType
import com.option.domain.market.vo.Feeds
import com.option.domain.market.vo.MacroSeries
import com.option.domain.market.util.MarketTime
import com.option.domain.model.calculator.ta.Bar
import com.option.domain.model.calculator.ta.IndicatorSeries
import com.option.domain.model.calculator.ta.OutsideInputs
import com.option.domain.model.calculator.ta.TaRules
import com.option.domain.model.calculator.ta.TaScoreCalculator
import com.option.domain.model.entity.Publication
import com.option.domain.model.entity.TaScore
import com.option.domain.model.repository.PublicationRepository
import com.option.domain.model.repository.ScoreRepository
import com.option.domain.model.repository.TaScoreBatchRepository
import com.option.domain.model.repository.TaScoreRepository
import com.option.domain.model.repository.TickerDailyMetricRepository
import com.option.domain.model.service.BackfillModelService
import com.option.domain.model.vo.IvSource
import com.option.domain.model.vo.ModelVersions
import com.option.domain.model.vo.PublicationStatus
import com.option.domain.model.vo.ScoreSubjects
import com.option.support.FakeHttpApi.Reply
import com.option.support.IntegrationTest
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.TestPropertySource
import org.springframework.test.context.bean.override.mockito.MockitoBean
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime

@TestPropertySource(properties = ["universe.only=AAA", "job.backfill-retry-wait=0s"])
class BackfillIntegrationTest : IntegrationTest() {
    @MockitoBean lateinit var window: BackfillWindow
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var jobRunner: JobRunner
    @Autowired lateinit var backfillJob: com.option.domain.pipeline.job.BackfillJob
    @Autowired lateinit var backfillModelJob: com.option.domain.pipeline.job.BackfillModelJob
    @Autowired lateinit var backfillModelService: BackfillModelService
    @Autowired lateinit var sessions: MarketSessionRepository
    @Autowired lateinit var optionDaily: OptionDailyRepository
    @Autowired lateinit var stockDaily: StockDailyRepository
    @Autowired lateinit var macroDaily: MacroDailyRepository
    @Autowired lateinit var publications: PublicationRepository
    @Autowired lateinit var metrics: TickerDailyMetricRepository
    @Autowired lateinit var scores: ScoreRepository
    @Autowired lateinit var events: EventCalendarRepository
    @Autowired lateinit var taScores: TaScoreRepository
    @Autowired lateinit var taScoreBatch: TaScoreBatchRepository

    private val base = LocalDate.of(2024, 3, 4)
    private val target = LocalDate.of(2024, 3, 5)

    @Test
    fun `백필 발표마다 일봉 백테스트 점수를 만들고 옵션 지표 역산과 범위 채점도 그대로 한다`() {
        reset()
        saveSessions()
        saveBars()
        macroDaily.save(MacroDaily(series = MacroSeries.TBILL_3M, obsDate = base, value = 5.0, provider = "fred", receivedAt = Instant.now()))
        macroDaily.save(MacroDaily(series = MacroSeries.CNN_FEAR_GREED, obsDate = base, value = 10.0, provider = "cnn", receivedAt = Instant.now()))
        // 창 안의 CPI는 걸리고 같은 창의 실적은 과거 실적일이 없는 백테스트라 넣지 않는다
        events.save(EventCalendar(eventDate = base.plusDays(2), eventType = EventType.CPI, symbol = "", title = "CPI", source = "test"))
        events.save(EventCalendar(eventDate = base.plusDays(2), eventType = EventType.EARNINGS, symbol = "AAA", title = null, source = "test"))
        // 1AAA 같은 비표준 계약은 조회 대상에서 빠진다.
        fakeAlpaca.on("/v2/options/contracts", contractsReply)
        fakeAlpaca.on("/v1beta1/options/bars", barsReply)

        val context = jobRunner.start(backfillJob, LocalDate.of(2026, 11, 2))
        jobRunner.execute(context)
        assertThat(context.symbolsFailed).isZero()
        assertThat(context.stoppedEarly).isFalse()
        val rows = optionDaily.findByUnderlyingAndSessionDateAndFeed("AAA", base, Feeds.OPRA)
        assertThat(rows.filter { it.barDate == base }).hasSize(2)

        val modelContext = jobRunner.start(backfillModelJob, LocalDate.of(2026, 11, 2))
        jobRunner.execute(modelContext, backfillModelService::compute)
        assertThat(modelContext.symbolsFailed).isZero()

        val publication = publications.findAll().single()
        assertThat(publication.status).isEqualTo(PublicationStatus.BACKFILL)
        val id = publication.publicationId!!
        val metric = metrics.findByPublicationIdAndSymbol(id, "AAA")!!
        assertThat(metric.pcrVolume).isEqualTo(0.4)
        assertThat(metric.dayIv!!).isBetween(0.1, 1.0)

        // 범위 채점은 역산 IV로 그대로 하고, 과거 OI가 없어서 맥스페인은 채점하지 않는다.
        val saved = scores.findByTargetSession(target)
        assertThat(saved).isNotEmpty.allMatch { it.ivSource == IvSource.BACKFILL }
        assertThat(saved.single { it.subject == ScoreSubjects.EXPECTED_MOVE }.hit).isNotNull()
        assertThat(saved.map { it.subject }).doesNotContain(ScoreSubjects.MAXPAIN)

        val ta = taScores.findByPublicationIdAndSymbol(id, "AAA")!!
        assertThat(ta.trend).isNotNull()
        assertThat(ta.momentum).isNotNull()
        // 과거 미결제약정이 없어 옵션 포지션 범주는 평가 불가다
        assertThat(ta.positioning).isNull()
        assertThat(ta.votes["maxpain"]).isNull()
        assertThat(ta.votes["walls"]).isNull()
        assertThat(ta.wallPublicationId).isNull()
        // 백필에는 iv30이 없어 IV 순위가 비고, PCR 이력이 252일이 안 돼 옵션 심리도 빈다
        assertThat(ta.values["iv"]).isNull()
        assertThat(ta.options).isNull()
        assertThat(ta.values["sentiment"]).isEqualTo(10.0)
        assertThat(ta.market).isEqualTo(1.0)
        assertThat(ta.events).containsExactly(EventType.CPI)
        assertThat(ta.factor).isEqualTo(0.8)

        // 다시 돌려도 같은 세션의 BACKFILL 발표와 점수 행은 하나다.
        val again = jobRunner.start(backfillModelJob, LocalDate.of(2026, 11, 2))
        jobRunner.execute(again, backfillModelService::compute)
        assertThat(again.symbolsFailed).isZero()
        assertThat(publications.findAll().count()).isEqualTo(1)
        assertThat(scores.findByTargetSession(target)).hasSameSizeAs(saved)
        assertThat(taScores.countByPublicationId(id)).isEqualTo(1)
    }

    @Test
    fun `규칙 버전이 바뀌면 백테스트 점수만 다시 만들고 실채점 점수는 그대로 둔다`() {
        reset()
        saveSessions()
        saveBars()
        val backfill = publications.save(Publication(sessionDate = base, modelVersion = ModelVersions.BACKFILL, status = PublicationStatus.BACKFILL))
        val live = publications.save(Publication(sessionDate = base, modelVersion = ModelVersions.LIVE, status = PublicationStatus.PUBLISHED))
        val bar = Bar(base, 100.0, 100.0, 100.0, 100.0, null, null)
        val result = TaScoreCalculator.score(IndicatorSeries(listOf(bar)), 0, OutsideInputs())
        taScoreBatch.insertAll(listOf(TaScore.of(live.publicationId!!, "AAA", result, OutsideInputs(), emptyList(), null)))

        backfillModelService.compute(jobRunner.start(backfillModelJob, LocalDate.of(2026, 11, 2)))
        assertThat(taScores.countByPublicationId(backfill.publicationId!!)).isEqualTo(1)

        // 규칙이 바뀐 것처럼 두 행의 버전을 옛것으로 돌린다
        jdbc.update("UPDATE ta_score SET rules_version = 'ta-rules-v0'")
        backfillModelService.compute(jobRunner.start(backfillModelJob, LocalDate.of(2026, 11, 2)))

        assertThat(taScores.findByPublicationIdAndSymbol(backfill.publicationId!!, "AAA")!!.rulesVersion).isEqualTo(TaRules.RULES_VERSION)
        assertThat(taScores.findByPublicationIdAndSymbol(live.publicationId!!, "AAA")!!.rulesVersion).isEqualTo("ta-rules-v0")
        assertThat(taScoreBatch.deleteOutdatedBackfill("ta-rules-v9", TaRules.CALIBRATION_VERSION)).isEqualTo(1)
        assertThat(taScores.countByPublicationId(live.publicationId!!)).isEqualTo(1)
    }

    @Test
    fun `백테스트 초기화는 백테스트 점수만 전부 지운다`() {
        reset()
        val backfill = publications.save(Publication(sessionDate = base, modelVersion = ModelVersions.BACKFILL, status = PublicationStatus.BACKFILL))
        val live = publications.save(Publication(sessionDate = base, modelVersion = ModelVersions.LIVE, status = PublicationStatus.PUBLISHED))
        val result = TaScoreCalculator.score(IndicatorSeries(listOf(Bar(base, 100.0, 100.0, 100.0, 100.0, null, null))), 0, OutsideInputs())
        taScoreBatch.insertAll(
            listOf(backfill, live).map { TaScore.of(it.publicationId!!, "AAA", result, OutsideInputs(), emptyList(), null) },
        )

        val context = jobRunner.start(backfillModelJob, LocalDate.of(2026, 11, 2))
        backfillModelService.resetBacktest(context)

        assertThat(context.rowsWritten).isEqualTo(1)
        assertThat(taScores.countByPublicationId(backfill.publicationId!!)).isZero()
        assertThat(taScores.countByPublicationId(live.publicationId!!)).isEqualTo(1)
    }

    @Test
    fun `백필이 실패하면 이어서 다시 돌고 끝난 백필은 다시 돌지 않는다`() {
        reset()
        fakeAlpaca.on("/v2/options/contracts", contractsReply)
        fakeAlpaca.on("/v1beta1/options/bars", Reply(status = 500))

        // 재시도 3번까지 실패하면 Job이 FAILED로 남고 행은 하나도 안 들어간다.
        val failed = jobRunner.start(backfillJob, LocalDate.of(2026, 11, 2))
        jobRunner.execute(failed)
        assertThat(opraRows()).isZero()
        assertThat(jdbc.queryForObject("SELECT count(*) FROM batch_job_execution WHERE status = 'FAILED'", Long::class.java)).isEqualTo(4)
        val contractCalls = fakeAlpaca.queries.count { it.contains("underlying_symbols") }

        // 다시 돌리면 같은 실행을 이어 간다. 계약 목록은 다시 받지 않는다.
        fakeAlpaca.on("/v1beta1/options/bars", barsReply)
        jobRunner.execute(jobRunner.start(backfillJob, LocalDate.of(2026, 11, 3)))
        assertThat(opraRows()).isEqualTo(2)
        assertThat(fakeAlpaca.queries.count { it.contains("underlying_symbols") }).isEqualTo(contractCalls)
        assertThat(jdbc.queryForObject("SELECT count(*) FROM batch_job_instance", Long::class.java)).isEqualTo(1)

        // 끝난 백필은 다시 돌리지 않는다. 돌리면 행이 전부 중복된다.
        jobRunner.execute(jobRunner.start(backfillJob, LocalDate.of(2026, 11, 4)))
        assertThat(opraRows()).isEqualTo(2)
    }

    private fun opraRows(): Long =
        jdbc.queryForObject("SELECT count(*) FROM option_daily WHERE feed = 'opra'", Long::class.java)!!

    private fun reset() {
        whenever(window.isPaused()).thenReturn(false)
        jdbc.execute(
            """
            TRUNCATE score, ta_score, ticker_daily_metric, publication, raw_file, backfill_target,
                macro_daily, event_calendar, stock_daily, option_daily, market_session, batch_job_instance
                RESTART IDENTITY CASCADE
            """,
        )
        fakeAlpaca.reset()
    }

    private fun saveSessions() {
        sessions.saveAll(
            generateSequence(base.minusDays(1)) { it.plusDays(1) }.take(5).filter { it.dayOfWeek.value <= 5 }.map {
                MarketSession(it, it.atTime(LocalTime.of(9, 30)).atZone(MarketTime.ET).toInstant(), it.atTime(LocalTime.of(16, 0)).atZone(MarketTime.ET).toInstant())
            }.toList(),
        )
    }

    // 기준일까지 오르는 평일 봉 30개와 다음 거래일 봉. 이동평균과 RSI가 생길 만큼이다
    private fun saveBars() {
        val days = generateSequence(base) { it.minusDays(1) }.filter { it.dayOfWeek.value <= 5 }.take(30).toList().reversed()
        val closes = days.mapIndexed { i, day -> day to 71.0 + i } + (target to 101.0)
        closes.forEach { (date, close) ->
            stockDaily.save(StockDaily(symbol = "AAA", sessionDate = date, feed = Feeds.SIP, openPrice = close, highPrice = close, lowPrice = close, closeRaw = close, closeAdj = close, volume = 1, tradeCount = 1, vwap = close, receivedAt = Instant.now()))
        }
    }

    private val contractsReply = Reply(
        body = """{"option_contracts":[{"symbol":"AAA240308C00100000"},{"symbol":"AAA240308P00100000"},{"symbol":"1AAA240308C00100000"}],"next_page_token":null}""",
    )

    private val barsReply = Reply(
        body = """{"bars":{
          "AAA240308C00100000":[{"t":"2024-03-04T05:00:00Z","o":2,"h":2,"l":2,"c":2.0,"v":100,"n":3,"vw":2}],
          "AAA240308P00100000":[{"t":"2024-03-04T05:00:00Z","o":2,"h":2,"l":2,"c":1.8,"v":40,"n":3,"vw":2}]
        },"next_page_token":null}""",
    )
}
