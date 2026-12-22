package com.option.domain.pipeline

import com.option.domain.collection.repository.RawFileRepository
import com.option.domain.collection.service.JobRunner
import com.option.domain.collection.service.RunContext
import com.option.domain.collection.service.SnapshotCollector
import com.option.domain.collection.vo.FailureCategory
import com.option.domain.journal.dto.request.JournalRequest
import com.option.domain.journal.entity.Journal
import com.option.domain.journal.repository.JournalRepository
import com.option.domain.journal.service.JournalService
import com.option.domain.journal.vo.JournalDirection
import com.option.domain.market.entity.Instrument
import com.option.domain.market.entity.MarketSession
import com.option.domain.market.entity.StockDaily
import com.option.domain.market.repository.InstrumentRepository
import com.option.domain.market.repository.MarketSessionRepository
import com.option.domain.market.repository.OptionDailyBatchRepository
import com.option.domain.market.repository.OptionDailyRepository
import com.option.domain.market.repository.StockDailyRepository
import com.option.domain.market.vo.Feeds
import com.option.domain.market.util.MarketTime
import com.option.domain.market.vo.SymbolGroup
import com.option.domain.market.entity.EventCalendar
import com.option.domain.market.entity.MacroDaily
import com.option.domain.market.entity.OptionDaily
import com.option.domain.market.repository.MacroDailyRepository
import com.option.domain.market.vo.EventType
import com.option.domain.market.vo.MacroSeries
import com.option.domain.market.vo.OptionType
import com.option.domain.model.calculator.RiskCalculator
import com.option.domain.model.calculator.RiskLevel
import com.option.domain.model.entity.Publication
import com.option.domain.model.entity.TickerDailyMetric
import com.option.domain.model.repository.MarketRiskRepository
import com.option.domain.model.repository.PublicationRepository
import com.option.domain.model.repository.TaScoreRepository
import com.option.domain.model.repository.ScoreRepository
import com.option.domain.model.repository.TickerDailyMetricRepository
import com.option.domain.model.service.PublishService
import com.option.domain.model.service.ScoringService
import com.option.domain.model.vo.PublicationStatus
import com.option.domain.model.vo.ScoreSubjects
import com.option.domain.pipeline.service.PipelineService
import com.option.global.apiPayLoad.error.JournalErrorCode
import com.option.global.apiPayLoad.error.ModelErrorCode
import com.option.global.apiPayLoad.exception.BusinessException
import com.option.support.FakeHttpApi.Reply
import com.option.support.IntegrationTest
import io.micrometer.core.instrument.MeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.assertj.core.api.Assertions.within
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.support.TransactionTemplate
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream

class PipelineIntegrationTest : IntegrationTest() {
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var transactions: TransactionTemplate
    @Autowired lateinit var pipeline: PipelineService
    @Autowired lateinit var jobRunner: JobRunner
    @Autowired lateinit var snapshotJob: com.option.domain.pipeline.job.SnapshotJob
    @Autowired lateinit var contractJob: com.option.domain.pipeline.job.ContractJob
    @Autowired lateinit var publishJob: com.option.domain.pipeline.job.PublishJob
    @Autowired lateinit var snapshotCollector: SnapshotCollector
    @Autowired lateinit var publishService: PublishService
    @Autowired lateinit var scoringService: ScoringService
    @Autowired lateinit var journalService: JournalService

    @Autowired lateinit var journalRepository: JournalRepository
    @Autowired lateinit var meterRegistry: MeterRegistry
    @Autowired lateinit var rawFiles: RawFileRepository
    @Autowired lateinit var optionDaily: OptionDailyRepository
    @Autowired lateinit var optionDailyBatch: OptionDailyBatchRepository
    @Autowired lateinit var stockDaily: StockDailyRepository
    @Autowired lateinit var sessions: MarketSessionRepository
    @Autowired lateinit var instruments: InstrumentRepository
    @Autowired lateinit var publications: PublicationRepository
    @Autowired lateinit var metrics: TickerDailyMetricRepository
    @Autowired lateinit var scores: ScoreRepository

    private val session = LocalDate.of(2026, 10, 30)
    private val target = LocalDate.of(2026, 11, 2)

    @BeforeEach
    fun clean() {
        fakeAlpaca.reset()
        jdbc.execute(
            """
            TRUNCATE score, journal, ta_score, market_risk, ticker_daily_metric, publication,
                raw_file, event_calendar,
                macro_daily, stock_daily, option_daily, market_session, instrument RESTART IDENTITY CASCADE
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
    }

    private fun snapshotBody(underlying: String, bid: Int = 2) = """
        {"snapshots":{
          "${underlying}261106C00100000":{"latestQuote":{"ap":3,"bp":$bid,"t":"2026-10-30T19:59:59Z"},"impliedVolatility":0.3,
            "greeks":{"gamma":0.02},"dailyBar":{"c":2.5,"h":3,"l":2,"o":2,"n":5,"t":"2026-10-30T04:00:00Z","v":100,"vw":2.4}},
          "${underlying}261106P00100000":{"latestQuote":{"ap":3,"bp":$bid,"t":"2026-10-30T19:59:59Z"},"impliedVolatility":0.32,
            "greeks":{"gamma":0.01},"dailyBar":{"c":2.5,"h":3,"l":2,"o":2,"n":5,"t":"2026-10-30T04:00:00Z","v":50,"vw":2.4}}
        },"next_page_token":null}
    """

    private fun runSnapshotJob(): RunContext {
        val context = jobRunner.start(snapshotJob, session)
        jobRunner.execute(context, snapshotCollector::collect)
        return context
    }

    private fun stubSnapshots(bid: Int = 2) {
        for (symbol in listOf("AAA", "BBB")) {
            fakeAlpaca.on("/v1beta1/options/snapshots/$symbol", Reply(body = snapshotBody(symbol, bid)))
        }
    }

    private fun stubContracts(openInterest: Long? = 1000, oiDate: LocalDate = session.minusDays(1), copies: Int = 1) {
        fakeAlpaca.on("/v2/options/contracts") { query ->
            val underlying = query.substringAfter("underlying_symbols=").substringBefore('&')
            val call = """{"symbol":"${underlying}261106C00100000","expiration_date":"2026-11-06","strike_price":"100","type":"call","open_interest":$openInterest,"open_interest_date":"$oiDate"}"""
            val put = """{"symbol":"${underlying}261106P00100000","expiration_date":"2026-11-06","strike_price":"100","type":"put","open_interest":$openInterest,"open_interest_date":"$oiDate"}"""
            val contracts = List(copies) { "$call,$put" }.joinToString(",")
            Reply(body = """{"option_contracts":[$contracts],"next_page_token":null}""")
        }
    }

    private fun runContractJob(): RunContext {
        val context = jobRunner.start(contractJob, session)
        jobRunner.execute(context, contractCollector::collect)
        return context
    }

    // 실패 분류는 DB가 아니라 메트릭에 남는다. 테스트끼리 카운터를 공유해서 차이로 본다.
    private fun failures(category: FailureCategory): Double =
        meterRegistry.find("option.failure").tag("category", category.name).counters().sumOf { it.count() }

    @Test
    fun `종목 하나의 실패를 분류해 기록하고 나머지는 계속 수집한다`() {
        fakeAlpaca.on("/v1beta1/options/snapshots/AAA", Reply(429))
        fakeAlpaca.on("/v1beta1/options/snapshots/BBB", Reply(body = snapshotBody("BBB")))

        val before = failures(FailureCategory.RATE_LIMIT)

        val context = runSnapshotJob()

        assertThat(context.symbolsOk).isEqualTo(1)
        assertThat(context.symbolsFailed).isEqualTo(1)
        assertThat(failures(FailureCategory.RATE_LIMIT) - before).isEqualTo(1.0)
        assertThat(optionDaily.count()).isEqualTo(2)
        assertThat(rawFiles.count()).isEqualTo(1)
    }

    @Test
    fun `429가 한 번 오면 같은 호출을 다시 해서 그 종목도 받는다`() {
        fakeAlpaca.on("/v1beta1/options/snapshots/AAA", Reply(body = snapshotBody("AAA")))
        fakeAlpaca.once("/v1beta1/options/snapshots/AAA", Reply(429))
        fakeAlpaca.on("/v1beta1/options/snapshots/BBB", Reply(body = snapshotBody("BBB")))

        val context = runSnapshotJob()

        assertThat(context.symbolsOk).isEqualTo(2)
        assertThat(context.symbolsFailed).isZero()
        assertThat(rawFiles.count()).isEqualTo(2)
    }

    @Test
    fun `응답이 늦으면 설정한 타임아웃으로 끊고 TIMEOUT으로 분류한다`() {
        fakeAlpaca.on("/v1beta1/options/snapshots/AAA", Reply(body = "{}", delayMillis = 3000))
        fakeAlpaca.on("/v1beta1/options/snapshots/BBB", Reply(500))

        val timeouts = failures(FailureCategory.TIMEOUT)
        val serverErrors = failures(FailureCategory.SERVER_ERROR)

        val context = runSnapshotJob()

        assertThat(context.symbolsFailed).isEqualTo(2)
        assertThat(failures(FailureCategory.TIMEOUT) - timeouts).isEqualTo(1.0)
        assertThat(failures(FailureCategory.SERVER_ERROR) - serverErrors).isEqualTo(1.0)
    }

    @Test
    fun `같은 날 스냅샷을 다시 돌려도 네 행에 처음 받은 시세가 남는다`() {
        stubSnapshots()
        assertThat(runSnapshotJob().rowsWritten).isEqualTo(4)

        stubSnapshots(bid = 1)
        val again = runSnapshotJob()

        assertThat(again.symbolsFailed).isZero()
        assertThat(again.rowsWritten).isZero()
        val rows = optionDaily.findAll()
        assertThat(rows).hasSize(4).allSatisfy { assertThat(it.bid).isEqualTo(2.0) }
        assertThat(optionDailyBatch.insertSnapshots(rows)).isZero()
    }

    @Test
    fun `요청 세션보다 새로운 시세는 적재하지 않고 다른 종목은 저장한다`() {
        stubSnapshots()
        val nextSessionBody = snapshotBody("AAA").replace("2026-10-30T19:59:59Z", "2026-11-02T15:00:00Z")
        fakeAlpaca.on("/v1beta1/options/snapshots/AAA", Reply(body = nextSessionBody))

        val context = runSnapshotJob()

        assertThat(context.symbolsFailed).isEqualTo(1)
        assertThat(context.rowsWritten).isEqualTo(2)
        assertThat(optionDaily.findAll()).hasSize(2).allSatisfy { assertThat(it.underlying).isEqualTo("BBB") }
    }

    @Test
    fun `계약을 먼저 받으면 같은 계약이 두 번 와도 한 행에 시세와 미결제약정이 모인다`() {
        stubContracts(copies = 2)
        assertThat(runContractJob().symbolsFailed).isZero()
        assertThat(optionDaily.findAll()).hasSize(4).allSatisfy {
            assertThat(it.openInterest).isEqualTo(1000)
            assertThat(it.bid).isNull()
        }

        stubSnapshots()
        assertThat(runSnapshotJob().rowsWritten).isEqualTo(4)

        assertThat(optionDaily.findAll()).hasSize(4).allSatisfy {
            assertThat(it.openInterest).isEqualTo(1000)
            assertThat(it.oiAsOfDate).isEqualTo(session.minusDays(1))
            assertThat(it.oiDelayDays).isEqualTo(1)
            assertThat(it.bid).isEqualTo(2.0)
            assertThat(it.priceAsOf).isNotNull()
        }
    }

    @Test
    fun `스냅샷을 먼저 받으면 같은 행의 시세가 유지되고 미결제약정이 붙는다`() {
        stubSnapshots()
        assertThat(runSnapshotJob().rowsWritten).isEqualTo(4)
        stubContracts()
        assertThat(runContractJob().symbolsFailed).isZero()

        assertThat(optionDaily.findAll()).hasSize(4).allSatisfy {
            assertThat(it.bid).isEqualTo(2.0)
            assertThat(it.priceAsOf).isNotNull()
            assertThat(it.openInterest).isEqualTo(1000)
            assertThat(it.oiAsOfDate).isEqualTo(session.minusDays(1))
            assertThat(it.oiDelayDays).isEqualTo(1)
        }
    }

    @Test
    fun `계약을 다시 받을 때 미결제약정이 비어 있으면 기존 값과 기준일이 남는다`() {
        stubContracts()
        assertThat(runContractJob().symbolsFailed).isZero()

        stubContracts(openInterest = null, oiDate = session)
        assertThat(runContractJob().symbolsFailed).isZero()

        assertThat(optionDaily.findAll()).hasSize(4).allSatisfy {
            assertThat(it.openInterest).isEqualTo(1000)
            assertThat(it.oiAsOfDate).isEqualTo(session.minusDays(1))
            assertThat(it.oiDelayDays).isEqualTo(1)
        }
    }

    @Test
    fun `계약을 다시 받으면 기준일이 더 최근인 미결제약정만 반영한다`() {
        stubContracts()
        assertThat(runContractJob().symbolsFailed).isZero()

        stubContracts(openInterest = 2000, oiDate = session)
        assertThat(runContractJob().symbolsFailed).isZero()
        stubContracts(openInterest = 3000, oiDate = session)
        assertThat(runContractJob().symbolsFailed).isZero()
        stubContracts(openInterest = 4000, oiDate = session.minusDays(1))
        assertThat(runContractJob().symbolsFailed).isZero()

        assertThat(optionDaily.findAll()).hasSize(4).allSatisfy {
            assertThat(it.openInterest).isEqualTo(2000)
            assertThat(it.oiAsOfDate).isEqualTo(session)
            assertThat(it.oiDelayDays).isZero()
        }
    }

    @Test
    fun `동시에 계약을 적재해도 최신 미결제약정 값과 기준일이 함께 남는다`() {
        stubContracts(oiDate = session.minusDays(2))
        assertThat(runContractJob().rowsWritten).isEqualTo(4)
        stubContracts(oiDate = session)

        val executor = Executors.newSingleThreadExecutor()
        try {
            val competingJob = requireNotNull(transactions.execute {
                jdbc.update(
                    "update option_daily set open_interest = 2000, oi_as_of_date = ?, oi_delay_days = 1",
                    session.minusDays(1),
                )
                val job = executor.submit<RunContext> { runContractJob() }
                await().atMost(Duration.ofSeconds(10)).until {
                    jdbc.queryForObject(
                        """
                        select exists (
                            select 1 from pg_stat_activity
                            where wait_event_type = 'Lock' and query ilike '%option_daily%'
                        )
                        """,
                        Boolean::class.java,
                    ) == true
                }
                job
            })

            val context = competingJob.get(10, TimeUnit.SECONDS)
            assertThat(context.symbolsFailed).isZero()
            assertThat(context.rowsWritten).isEqualTo(4)
            assertThat(optionDaily.findAll()).hasSize(4).allSatisfy {
                assertThat(it.openInterest).isEqualTo(1000)
                assertThat(it.oiAsOfDate).isEqualTo(session)
                assertThat(it.oiDelayDays).isZero()
            }
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `두 API의 계약 집합이 달라도 겹치는 계약만 합쳐지고 나머지는 있는 값만 남는다`() {
        // 스냅샷은 C100과 P100, 계약은 C100과 C105. 서로 억지로 연결하지 않는다
        stubSnapshots()
        assertThat(runSnapshotJob().symbolsFailed).isZero()
        fakeAlpaca.on("/v2/options/contracts") { query ->
            val underlying = query.substringAfter("underlying_symbols=").substringBefore('&')
            fun call(strike: String) =
                """{"symbol":"${underlying}261106C00${strike}000","expiration_date":"2026-11-06","strike_price":"${strike}","type":"call","open_interest":1000,"open_interest_date":"${session.minusDays(1)}"}"""
            Reply(body = """{"option_contracts":[${call("100")},${call("105")}],"next_page_token":null}""")
        }
        assertThat(runContractJob().symbolsFailed).isZero()

        val rows = optionDaily.findByUnderlyingAndSessionDateAndFeed("AAA", session, Feeds.INDICATIVE).associateBy { it.contractSymbol }
        assertThat(rows).hasSize(3)
        rows.getValue("AAA261106C00100000").let {
            assertThat(it.bid).isEqualTo(2.0)
            assertThat(it.openInterest).isEqualTo(1000)
        }
        rows.getValue("AAA261106P00100000").let {
            assertThat(it.bid).isEqualTo(2.0)
            assertThat(it.openInterest).isNull()
        }
        rows.getValue("AAA261106C00105000").let {
            assertThat(it.bid).isNull()
            assertThat(it.priceAsOf).isNull()
            assertThat(it.openInterest).isEqualTo(1000)
        }
    }

    @Test
    fun `옵션 저장 중 한 종목이 실패하면 그 종목의 원본 기록과 옵션 행만 롤백된다`() {
        stubSnapshots()
        jdbc.execute(
            """
            create or replace function fail_aaa_option() returns trigger as ${'$'}${'$'}
            begin if new.underlying = 'AAA' then raise exception 'boom'; end if; return new; end
            ${'$'}${'$'} language plpgsql;
            create trigger fail_aaa_option before insert on option_daily
                for each row execute function fail_aaa_option();
            """,
        )
        try {
            val context = runSnapshotJob()

            assertThat(context.symbolsFailed).isEqualTo(1)
            assertThat(context.symbolsOk).isEqualTo(1)
            assertThat(optionDaily.findAll()).hasSize(2).allSatisfy { assertThat(it.underlying).isEqualTo("BBB") }
            // raw_file 행은 같은 트랜잭션이라 AAA 것이 남지 않는다. 디스크 파일은 남을 수 있다
            assertThat(rawFiles.findAll().map { it.symbol }).containsExactly("BBB")
        } finally {
            jdbc.execute("drop trigger if exists fail_aaa_option on option_daily; drop function if exists fail_aaa_option()")
        }
    }

    private fun recoveredSnapshots(): Double =
        meterRegistry.find("option.empty.recovered").tag("job", "snapshot").counter()?.count() ?: 0.0

    @Test
    fun `스냅샷 첫 응답이 비면 해당 종목만 재요청하고 복구된 응답을 저장한다`() {
        val path = "/v1beta1/options/snapshots/AAA"
        stubSnapshots()
        fakeAlpaca.once(path, Reply(body = """{"snapshots":{}}"""))
        val recoveredBefore = recoveredSnapshots()

        val context = runSnapshotJob()

        assertThat(context.symbolsOk).isEqualTo(2)
        assertThat(context.symbolsFailed).isZero()
        assertThat(fakeAlpaca.calls(path)).isEqualTo(2)
        assertThat(fakeAlpaca.calls("/v1beta1/options/snapshots/BBB")).isEqualTo(1)
        assertThat(recoveredSnapshots() - recoveredBefore).isEqualTo(1.0)
        assertThat(optionDaily.findAll().map { it.underlying }).containsExactlyInAnyOrder("AAA", "AAA", "BBB", "BBB")
        val files = rawFiles.findAll()
        assertThat(files.map { it.symbol }).containsExactlyInAnyOrder("AAA", "BBB")
        val aaaFile = files.single { it.symbol == "AAA" }
        val body = GZIPInputStream(Files.newInputStream(Path.of(aaaFile.path))).bufferedReader().use { it.readText() }
        assertThat(body).isEqualTo(snapshotBody("AAA"))
    }

    @Test
    fun `스냅샷이 재요청 세 번에도 비면 성공으로 세고 다른 종목만 저장한다`() {
        val path = "/v1beta1/options/snapshots/AAA"
        stubSnapshots()
        fakeAlpaca.on(path, Reply(body = """{"snapshots":{}}"""))
        val snapshotFailures = {
            meterRegistry.find("option.failure").tag("job", "snapshot").counters().sumOf { it.count() }
        }
        val failuresBefore = snapshotFailures()
        val recoveredBefore = recoveredSnapshots()

        val context = runSnapshotJob()

        assertThat(context.symbolsOk).isEqualTo(2)
        assertThat(context.symbolsFailed).isZero()
        assertThat(context.rowsWritten).isEqualTo(2)
        assertThat(fakeAlpaca.calls(path)).isEqualTo(4)
        assertThat(fakeAlpaca.calls("/v1beta1/options/snapshots/BBB")).isEqualTo(1)
        assertThat(snapshotFailures()).isEqualTo(failuresBefore)
        assertThat(recoveredSnapshots()).isEqualTo(recoveredBefore)
        assertThat(optionDaily.findAll()).hasSize(2).allSatisfy { assertThat(it.underlying).isEqualTo("BBB") }
        assertThat(rawFiles.findAll()).hasSize(1).allSatisfy { assertThat(it.symbol).isEqualTo("BBB") }
    }

    @Test
    fun `스냅샷 첫 응답에 행이 있으면 재요청하지 않는다`() {
        stubSnapshots()
        val recoveredBefore = recoveredSnapshots()

        val context = runSnapshotJob()

        assertThat(context.symbolsOk).isEqualTo(2)
        assertThat(context.symbolsFailed).isZero()
        assertThat(fakeAlpaca.calls("/v1beta1/options/snapshots/AAA")).isEqualTo(1)
        assertThat(fakeAlpaca.calls("/v1beta1/options/snapshots/BBB")).isEqualTo(1)
        assertThat(recoveredSnapshots()).isEqualTo(recoveredBefore)
    }

    @Test
    fun `계약이 재요청 세 번에도 비면 예외 없이 넘어간다`() {
        fakeAlpaca.on("/v2/options/contracts", Reply(body = """{"option_contracts":[]}"""))

        val context = runContractJob()

        assertThat(context.symbolsOk).isEqualTo(2)
        assertThat(context.symbolsFailed).isZero()
        assertThat(fakeAlpaca.queries.count { it.split('&').contains("underlying_symbols=AAA") }).isEqualTo(4)
        assertThat(fakeAlpaca.queries.count { it.split('&').contains("underlying_symbols=BBB") }).isEqualTo(4)
        assertThat(optionDaily.count()).isZero()
        assertThat(rawFiles.count()).isZero()
    }

    private fun seedStock(symbol: String, date: LocalDate, closeRaw: Double, closeAdj: Double = closeRaw, volumeAdj: Long? = null) {
        stockDaily.save(
            StockDaily(symbol = symbol, sessionDate = date, feed = Feeds.SIP, openPrice = closeRaw, highPrice = closeRaw + 1, lowPrice = closeRaw - 1, closeRaw = closeRaw, closeAdj = closeAdj, volume = 1000, tradeCount = 10, vwap = closeRaw, volumeAdj = volumeAdj, receivedAt = Instant.now()),
        )
    }

    // 수집부터 발표, 재수집에도 고정, 채점까지 한 번에 지나간다.
    @Test
    fun `발표 후 원천이 바뀌어도 발표값은 그대로이고 채점은 수정 종가로 한다`() {
        instruments.save(Instrument(symbol = "AAA", name = "AAA Inc", symbolGroup = SymbolGroup.STOCK, inSp500 = true, asOfDate = session))
        fakeAlpaca.on("/v1beta1/options/snapshots/AAA", Reply(body = snapshotBody("AAA")))
        fakeAlpaca.on("/v1beta1/options/snapshots/BBB", Reply(body = snapshotBody("BBB")))
        fakeAlpaca.on(
            "/v2/options/contracts",
            Reply(
                body = """{"option_contracts":[
                  {"symbol":"AAA261106C00100000","expiration_date":"2026-11-06","strike_price":"100","type":"call","open_interest":"1000","open_interest_date":"2026-10-29","multiplier":"100","status":"active"},
                  {"symbol":"AAA261106P00100000","expiration_date":"2026-11-06","strike_price":"100","type":"put","open_interest":"500","open_interest_date":"2026-10-29","multiplier":"100","status":"active"},
                  {"symbol":"AAA261106C00105000","expiration_date":"2026-11-06","strike_price":"105","type":"call","open_interest":"7","open_interest_date":"2026-10-29","multiplier":"100","status":"active"}
                ],"next_page_token":null}""",
            ),
        )
        seedStock("AAA", session, 100.0)
        seedStock("BBB", session, 100.0)
        runSnapshotJob()

        // C: OI 갱신. 스냅샷에 없던 계약은 OI만 담은 행으로 들어간다.
        val contractContext = jobRunner.start(contractJob, session)
        jobRunner.execute(contractContext) { pipelineContractOnly(it) }
        val aaa = optionDaily.findByUnderlyingAndSessionDateAndFeed("AAA", session, Feeds.INDICATIVE).associateBy { it.contractSymbol }
        assertThat(aaa["AAA261106C00100000"]!!.openInterest).isEqualTo(1000)
        assertThat(aaa["AAA261106C00100000"]!!.oiDelayDays).isEqualTo(1)
        assertThat(aaa["AAA261106C00105000"]!!.gamma).isNull()
        assertThat(aaa["AAA261106C00105000"]!!.openInterest).isEqualTo(7)

        val context = jobRunner.start(publishJob, session)
        jobRunner.execute(context, publishService::compute)
        assertThat(context.symbolsFailed).isZero()

        val publication = publications.findAll().single()
        assertThat(publication.status).isEqualTo(PublicationStatus.COMPUTED)

        publishService.publish(session)
        assertThatThrownBy { publishService.publish(session) }
            .isInstanceOfSatisfying(BusinessException::class.java) { assertThat(it.errorCode).isEqualTo(ModelErrorCode.ALREADY_PUBLISHED) }

        val metric = metrics.findByPublicationIdAndSymbol(publication.publicationId!!, "AAA")!!
        assertThat(metric.targetSession).isEqualTo(target)
        assertThat(metric.weekTargetSession).isEqualTo(LocalDate.of(2026, 11, 6))
        // IV 평균 0.31, 1/252
        assertThat(metric.dayIv).isEqualTo(0.31)
        assertThat(metric.dayWidth!!).isBetween(1.9, 2.0)
        assertThat(metric.pcrVolume).isEqualTo(0.5)
        assertThat(metric.oiAsOfDate).isEqualTo(LocalDate.of(2026, 10, 29))
        // 콜 0.02×1000×100×100²×0.01 = 200000, 풋 −0.01×500×... = −50000
        assertThat(metric.gexWeekly).isEqualTo(150000.0)

        // 재수집으로 원천이 바뀌어도 발표값은 그대로다.
        jdbc.update("UPDATE option_daily SET gamma = 999, implied_vol = 9")
        assertThat(metrics.findByPublicationIdAndSymbol(publication.publicationId!!, "AAA")!!.dayIv).isEqualTo(0.31)

        // 저널: 정규장 시작 전에만 저장된다.
        val past = LocalDate.of(2026, 10, 1)
        assertThatThrownBy { journalService.save(1L, JournalRequest("AAA", past, JournalDirection.UP, JournalDirection.HOLD)) }
            .isInstanceOfSatisfying(BusinessException::class.java) { assertThat(it.errorCode).isEqualTo(JournalErrorCode.JOURNAL_CLOSED) }

        // 분할로 원시 종가가 절반이 돼도 수익률은 수정 종가 기준 +1%로 잡힌다.
        jdbc.update("UPDATE stock_daily SET close_adj = 50 WHERE symbol = 'AAA'")
        seedStock("AAA", target, 50.5, 50.5)
        seedStock("BBB", target, 99.0)
        val scored = scoringService.scoreSession(target)
        assertThat(scored).isGreaterThan(0)
        assertThat(scoringService.scoreSession(target)).isZero()
        assertThat(scores.count()).isEqualTo(scored.toLong())

        val saved = scores.findByTargetSession(target).filter { it.symbol == "AAA" }
        val em = saved.filter { it.subject == ScoreSubjects.EXPECTED_MOVE }
        assertThat(em).isNotEmpty()
        assertThat(em).allSatisfy {
            assertThat(it.actualReturn!!).isBetween(0.0099, 0.0101)
            assertThat(it.hit).isTrue()
        }
    }

    @Autowired lateinit var contractCollector: com.option.domain.collection.service.ContractCollector

    private fun pipelineContractOnly(context: com.option.domain.collection.service.RunContext) = contractCollector.collect(context)

    @Autowired lateinit var externalSources: com.option.domain.collection.service.ExternalSourceCollector
    @Autowired lateinit var events: com.option.domain.market.repository.EventCalendarRepository

    @Test
    fun `작업이 도는 동안만 실행 중 작업 수가 1이다`() {
        val running = { meterRegistry.get("option.job.running").gauge().value() }
        val context = jobRunner.start(snapshotJob, LocalDate.of(2026, 11, 2))
        var during = -1.0
        jobRunner.execute(context) { during = running() }

        assertThat(during).isEqualTo(1.0)
        assertThat(running()).isEqualTo(0.0)
    }

    @Test
    fun `같은 종목 같은 날 저널도 사용자마다 따로 저장되고 본인 것만 보인다`() {
        val session = LocalDate.of(2026, 11, 2)
        journalRepository.save(Journal(userId = 1L, symbol = "AAA", targetSession = session, direction = JournalDirection.UP, direction5 = JournalDirection.HOLD, memo = null))
        journalRepository.save(Journal(userId = 2L, symbol = "AAA", targetSession = session, direction = JournalDirection.DOWN, direction5 = JournalDirection.HOLD, memo = null))

        assertThat(journalService.getRecent(1L, 50).entries.map { it.direction }).containsExactly(JournalDirection.UP)
        assertThat(journalService.getRecent(2L, 50).entries.map { it.direction }).containsExactly(JournalDirection.DOWN)
    }

    @Test
    fun `실적일은 하루씩 조회하고 호출마다 원본 파일이 따로 남는다`() {
        val today = LocalDate.of(2026, 11, 2)
        fakeAlpaca.on(
            "/calendar/earnings",
            Reply(body = """{"earningsCalendar":[{"symbol":"AAA","date":"2026-11-02","hour":"amc"},{"symbol":"ZZZ","date":"2026-11-02","hour":"bmo"}]}"""),
        )
        fakeAlpaca.on("/cboe/2026-10-29_daily_options", Reply(body = """{"ratios":[{"name":"TOTAL PUT/CALL RATIO","value":"0.9"}]}"""))
        fakeAlpaca.on("/cboe/2026-10-30_daily_options", Reply(body = """{"ratios":[{"name":"TOTAL PUT/CALL RATIO","value":"1.1"}]}"""))

        val context = jobRunner.start(contractJob, session)
        jobRunner.execute(context) {
            externalSources.collectEarnings(it, today)
            externalSources.collectCboePcr(it, LocalDate.of(2026, 10, 29))
            externalSources.collectCboePcr(it, session)
        }

        assertThat(fakeAlpaca.queries).contains("from=2026-11-02&to=2026-11-02", "from=2026-12-02&to=2026-12-02")
        // 유니버스 밖 종목은 빠지고, 같은 이벤트가 여러 날 응답에 있어도 한 건이다.
        assertThat(events.findAll().map { it.symbol to it.eventDate }).containsExactly("AAA" to LocalDate.of(2026, 11, 3))
        val files = rawFiles.findAll()
        assertThat(files).hasSize(33)
        assertThat(files.map { it.path }.toSet()).hasSize(33)
    }

    @Test
    fun `CNN 직접 수집은 브라우저 헤더를 보내고 같은 날짜 중복 행을 한 건으로 저장한다`() {
        val today = LocalDate.of(2026, 12, 6)
        val path = "/cnn/graphdata/${today.minusDays(14)}"
        fakeAlpaca.on(
            path,
            Reply(
                body = """{"fear_and_greed_historical":{"data":[
                  {"x":1796256000000.0,"y":42.0,"rating":"fear"},
                  {"x":1796342400000.0,"y":39.5,"rating":"fear"},
                  {"x":1796428794000.0,"y":39.86,"rating":"fear"}
                ]}}""",
            ),
        )

        val context = jobRunner.start(contractJob, LocalDate.of(2026, 12, 4))
        jobRunner.execute(context) { externalSources.collectCnn(it, today) }

        val headers = fakeAlpaca.requestHeaders[path]
        assertThat(headers).isNotNull()
        assertThat(headers!!["referer"]).containsExactly("https://edition.cnn.com/markets/fear-and-greed")
        assertThat(headers["accept-language"]).containsExactly("en-US,en;q=0.9")
        assertThat(headers["origin"]).containsExactly("https://edition.cnn.com")

        val rows = macroDaily.findAll().filter { it.series == MacroSeries.CNN_FEAR_GREED }.sortedBy { it.obsDate }
        assertThat(rows.map { Triple(it.obsDate, it.value, it.provider) }).containsExactly(
            Triple(LocalDate.of(2026, 12, 3), 42.0, "cnn"),
            Triple(LocalDate.of(2026, 12, 4), 39.86, "cnn"),
        )
    }

    @Test
    fun `CNN 직접 수집이 418로 막히면 GitHub 미러 CSV로 폴백해 저장한다`() {
        val today = LocalDate.of(2026, 12, 6)
        fakeAlpaca.on("/cnn/graphdata/${today.minusDays(14)}", Reply(418, "I'm a teapot. You're a bot."))
        fakeAlpaca.on(
            "/cnn/mirror.csv",
            Reply(
                body = """
                    Date,Fear Greed,Rating
                    2026-11-01,55.0,neutral
                    2026-12-03,41.94,fear
                    2026-12-04,39.80,fear
                    2026-12-04,39.83,fear
                """.trimIndent(),
            ),
        )

        val context = jobRunner.start(contractJob, LocalDate.of(2026, 12, 4))
        jobRunner.execute(context) { externalSources.collectCnn(it, today) }

        val rows = macroDaily.findAll().filter { it.series == MacroSeries.CNN_FEAR_GREED }.sortedBy { it.obsDate }
        assertThat(rows.map { Triple(it.obsDate, it.value, it.provider) }).containsExactly(
            Triple(LocalDate.of(2026, 12, 3), 41.94, "cnn_mirror"),
            Triple(LocalDate.of(2026, 12, 4), 39.83, "cnn_mirror"),
        )
    }

    @Test
    fun `전체 시간이 read-timeout보다 길어도 데이터가 오는 동안은 끊지 않는다`() {
        // read-timeout 1초, 본문을 0.5초 간격으로 다섯 번 넘게 나눠 보내 전체 2.5초 이상 걸린다.
        fakeAlpaca.on("/v1beta1/options/snapshots/AAA", Reply(body = snapshotBody("AAA"), dripMillis = 500))
        fakeAlpaca.on("/v1beta1/options/snapshots/BBB", Reply(body = snapshotBody("BBB")))

        val context = runSnapshotJob()

        assertThat(context.symbolsFailed).isZero()
        assertThat(optionDaily.count()).isEqualTo(4)
    }

    @Test
    fun `재실행이 일부 실패해도 DB에 있는 값으로 계산한다`() {
        seedStock("AAA", session, 100.0)
        seedStock("BBB", session, 100.0)
        fakeAlpaca.on("/v1beta1/options/snapshots/AAA", Reply(body = snapshotBody("AAA")))
        fakeAlpaca.on("/v1beta1/options/snapshots/BBB", Reply(429))
        runSnapshotJob()
        // 두 번째 시도에 BBB를 채우고 AAA의 시세는 유지한다
        fakeAlpaca.on("/v1beta1/options/snapshots/BBB", Reply(body = snapshotBody("BBB")))
        runSnapshotJob()

        val context = jobRunner.start(publishJob, session)
        jobRunner.execute(context, publishService::compute)

        val id = publications.findAll().single().publicationId!!
        assertThat(metrics.findByPublicationIdAndSymbol(id, "AAA")!!.dayIv).isEqualTo(0.31)
        assertThat(metrics.findByPublicationIdAndSymbol(id, "BBB")!!.dayIv).isEqualTo(0.31)
    }

    @Autowired lateinit var macroDaily: MacroDailyRepository
    @Autowired lateinit var taScores: TaScoreRepository
    @Autowired lateinit var risks: MarketRiskRepository

    private fun macro(series: String, date: LocalDate, value: Double) {
        macroDaily.save(MacroDaily(series = series, obsDate = date, value = value, provider = "test", receivedAt = Instant.now()))
    }

    private fun seedOption(expiry: LocalDate, type: OptionType, strike: Double, iv: Double, delta: Double, oi: Long = 100) {
        val code = if (type == OptionType.CALL) "C" else "P"
        val contract = "AAA" + expiry.format(DateTimeFormatter.ofPattern("yyMMdd")) + code + "%08d".format((strike * 1000).toLong())
        optionDaily.save(
            OptionDaily(
                contractSymbol = contract, underlying = "AAA", expirationDate = expiry, strike = strike, optionType = type,
                sessionDate = session, provider = Feeds.PROVIDER_ALPACA, feed = Feeds.INDICATIVE, receivedAt = Instant.now(),
                barDate = session, volume = 10, impliedVol = iv, delta = delta, gamma = 0.01, openInterest = oi, oiAsOfDate = session,
            ),
        )
    }

    // 위험도 입력은 목업이 쓴 하루치 실제 값이라 보통이 나와야 한다
    @Test
    fun `하루 발표가 TA 점수와 위험도와 IV 열을 쓰고 직전 공개 발표의 벽으로 투표한다`() {
        instruments.save(Instrument(symbol = "AAA", name = "AAA", symbolGroup = SymbolGroup.STOCK, inSp500 = true, asOfDate = session))
        val days = sessions.findAll().map { it.sessionDate }.filter { !it.isAfter(session) }.sorted()
        days.forEachIndexed { i, day -> seedStock("AAA", day, 100.0 + i % 3, volumeAdj = 1000) }

        val weekly = LocalDate.of(2026, 11, 6)
        seedOption(weekly, OptionType.CALL, 100.0, 0.30, 0.5, oi = 1000)
        seedOption(weekly, OptionType.PUT, 100.0, 0.30, -0.5, oi = 500)
        val terms = listOf(LocalDate.of(2026, 11, 20) to 0.30, LocalDate.of(2026, 12, 18) to 0.32, LocalDate.of(2027, 1, 15) to 0.34)
        for ((expiry, iv) in terms) {
            seedOption(expiry, OptionType.CALL, 100.0, iv, 0.5)
            seedOption(expiry, OptionType.PUT, 100.0, iv, -0.5)
            seedOption(expiry, OptionType.PUT, 90.0, iv + 0.06, -0.25)
            seedOption(expiry, OptionType.CALL, 110.0, iv - 0.04, 0.25)
        }

        // 직전 공개 발표. 주간 만기가 같아서 이 벽을 쓴다
        val prior = publications.save(Publication(sessionDate = session.minusDays(1), modelVersion = "test", status = PublicationStatus.PUBLISHED))
        metrics.save(
            TickerDailyMetric(
                publicationId = prior.publicationId!!, symbol = "AAA", baseSession = session.minusDays(1), targetSession = session,
                weekTargetSession = session, maxpainExpiry = weekly, putWallStrike = 95.0, callWallStrike = 105.0,
            ),
        )

        // 다음 거래일 CPI와 창 안의 실적은 걸리고 6거래일 뒤 FOMC는 안 걸린다
        events.save(EventCalendar(eventDate = target, eventType = EventType.CPI, symbol = "", title = "CPI", source = "test"))
        events.save(EventCalendar(eventDate = LocalDate.of(2026, 11, 4), eventType = EventType.EARNINGS, symbol = "AAA", title = null, source = "test"))
        events.save(EventCalendar(eventDate = LocalDate.of(2026, 11, 9), eventType = EventType.FOMC, symbol = "", title = "FOMC", source = "test"))

        // 기준일 뒤 값은 쓰지 않는다
        macro(MacroSeries.VIX, session, 19.26)
        macro(MacroSeries.VIX, target, 99.0)
        macro(MacroSeries.VIX_3M, session, 20.78)
        macro(MacroSeries.VVIX, session, 89.93)
        macro(MacroSeries.HY_SPREAD, session.minusDays(28), 3.40)
        macro(MacroSeries.HY_SPREAD, session, 3.51)
        macro(MacroSeries.SKEW, session.minusDays(1), 152.6)
        macro(MacroSeries.CNN_FEAR_GREED, session, 34.86)

        val context = jobRunner.start(publishJob, session)
        jobRunner.execute(context, publishService::compute)
        val id = publications.findAll().single { it.sessionDate == session }.publicationId!!

        // BBB는 봉이 없어 TA 행이 모자라도 그대로 공개한다
        publishService.publish(session)
        assertThat(publications.findById(id).get().status).isEqualTo(PublicationStatus.PUBLISHED)
        assertThat(taScores.countByPublicationId(id)).isEqualTo(1)

        val metric = metrics.findByPublicationIdAndSymbol(id, "AAA")!!
        assertThat(metric.iv30).isNotNull()
        assertThat(metric.iv60).isNotNull()
        assertThat(metric.skew30).isNotNull()

        val score = taScores.findByPublicationIdAndSymbol(id, "AAA")!!
        assertThat(score.events).containsExactly(EventType.CPI, EventType.EARNINGS)
        assertThat(score.factor).isEqualTo(0.4)
        assertThat(score.values["sentiment"]).isEqualTo(34.86)
        assertThat(score.values["obv"]).isNotNull()
        assertThat(score.wallPublicationId).isEqualTo(prior.publicationId)
        assertThat(score.wallPut).isEqualTo(95.0)
        assertThat(score.wallCall).isEqualTo(105.0)
        assertThat(score.votes["walls"]).isNotNull()

        val risk = risks.findByPublicationId(id)!!
        assertThat(risk.level).isEqualTo(RiskLevel.NORMAL)
        assertThat(risk.score!!).isCloseTo(5.0 / 6, within(1e-9))
        assertThat(risk.indicators.map { it.stage }).containsExactly(1, 1, 0, 1, 1)
        val indicators = risk.indicators.associateBy { it.id }
        assertThat(indicators.getValue("vix").value).isEqualTo(19.26)
        assertThat(indicators.getValue("vix").date).isEqualTo(session)
        assertThat(indicators.getValue("hyLevel").value!!).isCloseTo(351.0, within(1e-9))
        assertThat(indicators.getValue("hyChange").value!!).isCloseTo(11.0, within(1e-9))
        val reference = risk.reference.associateBy { it.id }
        assertThat(reference).hasSize(10)
        // 위험도 행이 없는 날의 자료 없음 줄이 쓰는 id 목록과 같다
        assertThat(risk.indicators.map { it.id }).containsExactlyElementsOf(RiskCalculator.SCORED_IDS)
        assertThat(risk.reference.map { it.id }).containsExactlyElementsOf(RiskCalculator.REFERENCE_IDS)
        assertThat(reference.getValue("skew").date).isEqualTo(session.minusDays(1))
        assertThat(reference.getValue("ccc").value).isNull()
    }
}
