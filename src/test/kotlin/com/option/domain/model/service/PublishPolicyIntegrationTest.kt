package com.option.domain.model.service

import com.option.domain.collection.service.JobRunner
import com.option.domain.collection.service.RunContext
import com.option.domain.collection.service.StockBarCollector
import com.option.domain.collection.vo.RunStatus
import com.option.domain.market.entity.MarketSession
import com.option.domain.market.entity.OptionDaily
import com.option.domain.market.entity.StockDaily
import com.option.domain.market.repository.MarketSessionRepository
import com.option.domain.market.repository.OptionDailyRepository
import com.option.domain.market.repository.StockDailyRepository
import com.option.domain.market.util.MarketTime
import com.option.domain.market.vo.Feeds
import com.option.domain.market.vo.OptionType
import com.option.domain.model.entity.MarketRisk
import com.option.domain.model.repository.MarketRiskRepository
import com.option.domain.model.repository.PublicationRepository
import com.option.domain.model.repository.TaScoreRepository
import com.option.domain.model.repository.TickerDailyMetricRepository
import com.option.domain.model.vo.PublicationStatus
import com.option.domain.pipeline.job.PublishJob
import com.option.domain.pipeline.job.StockJob
import com.option.global.apiPayLoad.error.ModelErrorCode
import com.option.global.apiPayLoad.exception.BusinessException
import com.option.support.IntegrationTest
import io.micrometer.core.instrument.MeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.bean.override.mockito.MockitoBean
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime

// 부가 작업(위험도·채점) 실패와 계산 입력 부족이 발표를 막지 않는지 본다. 위험도 저장과 채점은 일부러 실패시킨다
class PublishPolicyIntegrationTest : IntegrationTest() {
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var jobRunner: JobRunner
    @Autowired lateinit var publishJob: PublishJob
    @Autowired lateinit var stockJob: StockJob
    @Autowired lateinit var publishService: PublishService
    @Autowired lateinit var meterRegistry: MeterRegistry
    @Autowired lateinit var sessions: MarketSessionRepository
    @Autowired lateinit var stockDaily: StockDailyRepository
    @Autowired lateinit var optionDaily: OptionDailyRepository
    @Autowired lateinit var publications: PublicationRepository
    @Autowired lateinit var metrics: TickerDailyMetricRepository
    @Autowired lateinit var taScores: TaScoreRepository

    @MockitoBean lateinit var risks: MarketRiskRepository
    @MockitoBean lateinit var scoringService: ScoringService
    @MockitoBean lateinit var stockBarCollector: StockBarCollector

    private val session = LocalDate.of(2026, 10, 30)
    private val previous = LocalDate.of(2026, 10, 29)

    @BeforeEach
    fun clean() {
        fakeAlpaca.reset()
        jdbc.execute(
            """
            TRUNCATE score, ta_score, market_risk, ticker_daily_metric, publication, forward_return,
                stock_daily, option_daily, market_session RESTART IDENTITY CASCADE
            """,
        )
        sessions.saveAll(
            generateSequence(LocalDate.of(2026, 10, 1)) { it.plusDays(1) }.take(60)
                .filter { it.dayOfWeek.value <= 5 }
                .map {
                    MarketSession(
                        it,
                        it.atTime(LocalTime.of(9, 30)).atZone(MarketTime.ET).toInstant(),
                        it.atTime(LocalTime.of(16, 0)).atZone(MarketTime.ET).toInstant(),
                    )
                }
                .toList(),
        )
        whenever(risks.save(any<MarketRisk>())).thenThrow(IllegalStateException("risk boom"))
        whenever(scoringService.scoreSession(any())).thenThrow(IllegalStateException("scoring boom"))
    }

    private fun seedStock(symbol: String, date: LocalDate) {
        stockDaily.save(
            StockDaily(symbol = symbol, sessionDate = date, feed = Feeds.SIP, openPrice = 100.0, highPrice = 101.0, lowPrice = 99.0, closeRaw = 100.0, closeAdj = 100.0, volume = 1000, tradeCount = 10, vwap = 100.0, receivedAt = Instant.now()),
        )
    }

    private fun seedOption(date: LocalDate, type: OptionType, oi: Long?) {
        val code = if (type == OptionType.CALL) "C" else "P"
        optionDaily.save(
            OptionDaily(
                contractSymbol = "AAA261106${code}00100000", underlying = "AAA", expirationDate = LocalDate.of(2026, 11, 6), strike = 100.0, optionType = type,
                sessionDate = date, provider = Feeds.PROVIDER_ALPACA, feed = Feeds.INDICATIVE, receivedAt = Instant.now(),
                barDate = date, volume = 10, impliedVol = 0.3, gamma = 0.01, openInterest = oi, oiAsOfDate = oi?.let { date },
            ),
        )
    }

    private fun partialRuns(context: RunContext): Double =
        meterRegistry.find("option.job").tag("job", context.job.name).tag("result", "partial").timers().sumOf { it.count().toDouble() }

    private fun count(context: RunContext, key: String): Long = context.counts()[key]?.toLong() ?: 0

    @Test
    fun `위험도 실패와 입력 부족이 있어도 종목 계산은 성공이고 경고 후 발표한다`() {
        // AAA는 당일 OI가 없어 전날 OI를 쓰고, BBB는 봉이 없어 빈 지표만 남는다
        seedStock("AAA", session)
        seedOption(session, OptionType.CALL, null)
        seedOption(session, OptionType.PUT, null)
        seedOption(previous, OptionType.CALL, 1000)
        seedOption(previous, OptionType.PUT, 500)

        val context = jobRunner.start(publishJob, session)
        val partialBefore = partialRuns(context)
        jobRunner.execute(context, publishService::compute)

        assertThat(context.symbolsFailed).isZero()
        assertThat(context.symbolsOk).isEqualTo(2)
        assertThat(partialRuns(context)).isEqualTo(partialBefore + 1)
        assertThat(count(context, "compute.no_stock_bar")).isEqualTo(1)
        assertThat(count(context, "compute.prior_oi")).isEqualTo(1)
        assertThat(count(context, "compute.no_ta")).isEqualTo(1)

        val publication = publications.findAll().single()
        assertThat(publication.status).isEqualTo(PublicationStatus.COMPUTED)
        val id = publication.publicationId!!
        // 이전 OI를 쓴 지표는 OI 기준일이 전날로 남는다
        assertThat(metrics.findByPublicationIdAndSymbol(id, "AAA")!!.oiAsOfDate).isEqualTo(previous)
        assertThat(metrics.findByPublicationIdAndSymbol(id, "BBB")!!.baseClose).isNull()

        // 위험도 행이 없고 TA 점수가 하나 모자라도 공개한다
        publishService.publish(session)
        assertThat(publications.findById(id).get().status).isEqualTo(PublicationStatus.PUBLISHED)
        assertThat(taScores.countByPublicationId(id)).isEqualTo(1)

        assertThatThrownBy { publishService.publish(session) }
            .isInstanceOfSatisfying(BusinessException::class.java) { assertThat(it.errorCode).isEqualTo(ModelErrorCode.ALREADY_PUBLISHED) }
    }

    @Test
    fun `당일 OI가 있으면 이전 OI 사용으로 세지 않는다`() {
        seedStock("AAA", session)
        seedOption(session, OptionType.CALL, 1000)
        seedOption(previous, OptionType.CALL, 7)

        val context = jobRunner.start(publishJob, session)
        jobRunner.execute(context, publishService::compute)

        assertThat(count(context, "compute.prior_oi")).isZero()
    }

    @Test
    fun `이전 OI는 현재 계약과 일치할 때만 쓰고 기준일에도 반영한다`() {
        // 현재는 CALL만 있고 이전 OI는 PUT뿐이라 일치하는 계약이 없다
        seedStock("AAA", session)
        seedOption(session, OptionType.CALL, null)
        seedOption(previous, OptionType.PUT, 500)

        val context = jobRunner.start(publishJob, session)
        jobRunner.execute(context, publishService::compute)

        assertThat(count(context, "compute.prior_oi")).isZero()
        val id = publications.findAll().single().publicationId!!
        assertThat(metrics.findByPublicationIdAndSymbol(id, "AAA")!!.oiAsOfDate).isNull()
    }

    @Test
    fun `현재 계약이 없으면 이전 OI를 세지 않는다`() {
        seedStock("AAA", session)
        seedOption(previous, OptionType.CALL, 1000)

        val context = jobRunner.start(publishJob, session)
        jobRunner.execute(context, publishService::compute)

        assertThat(count(context, "compute.prior_oi")).isZero()
        val id = publications.findAll().single().publicationId!!
        assertThat(metrics.findByPublicationIdAndSymbol(id, "AAA")!!.oiAsOfDate).isNull()
    }

    @Test
    fun `종목 계산이 전부 실패하면 COMPUTED로 올리지 않고 재실행해도 발표를 거절한다`() {
        seedStock("AAA", session)
        seedStock("BBB", session)
        // 지표 저장을 DB에서 막아 모든 종목이 개별 오류로 실패하게 한다
        jdbc.execute(
            """
            CREATE OR REPLACE FUNCTION fail_metric() RETURNS trigger AS ${'$'}${'$'} BEGIN RAISE EXCEPTION 'metric boom'; END ${'$'}${'$'} LANGUAGE plpgsql;
            CREATE TRIGGER fail_metric BEFORE INSERT ON ticker_daily_metric FOR EACH ROW EXECUTE FUNCTION fail_metric();
            """,
        )
        try {
            repeat(2) {
                val context = jobRunner.start(publishJob, session)
                val result = jobRunner.execute(context, publishService::compute)

                assertThat(result.status).isEqualTo(RunStatus.FAILED)
                assertThat(context.symbolsOk).isZero()
                assertThat(context.symbolsFailed).isEqualTo(2)
                // 종목별 오류가 남는다
                assertThat(context.failures.filter { it.core }).hasSize(2).allSatisfy { assertThat(it.message).contains("metric boom") }
            }
        } finally {
            jdbc.execute("DROP TRIGGER fail_metric ON ticker_daily_metric")
        }

        assertThat(publications.findAll()).hasSize(2).allSatisfy { assertThat(it.status).isEqualTo(PublicationStatus.COMPUTING) }
        assertThatThrownBy { publishService.publish(session) }
            .isInstanceOfSatisfying(BusinessException::class.java) { assertThat(it.errorCode).isEqualTo(ModelErrorCode.PUBLICATION_NOT_FOUND) }
        assertThat(publications.findAll()).noneMatch { it.status == PublicationStatus.PUBLISHED }
    }

    @Test
    fun `계산 결과가 없으면 발표를 거절한다`() {
        assertThatThrownBy { publishService.publish(session) }
            .isInstanceOfSatisfying(BusinessException::class.java) { assertThat(it.errorCode).isEqualTo(ModelErrorCode.PUBLICATION_NOT_FOUND) }
    }

    @Test
    fun `채점이 실패해도 일봉 수집 성공은 실패로 바뀌지 않고 부분 실패가 된다`() {
        // 일봉 수집은 핵심 단위 하나가 성공한 것으로 둔다
        whenever(stockBarCollector.collectSession(any(), any(), anyOrNull())).thenAnswer { call ->
            jobRunner.isolated(call.getArgument(0), "AAA,BBB") {}
            emptyList<String>()
        }

        val context = jobRunner.start(stockJob, session)
        val partialBefore = partialRuns(context)
        jobRunner.execute(context)

        assertThat(context.symbolsOk).isEqualTo(1)
        assertThat(context.symbolsFailed).isZero()
        assertThat(partialRuns(context)).isEqualTo(partialBefore + 1)
    }
}
