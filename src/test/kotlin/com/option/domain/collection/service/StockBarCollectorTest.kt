package com.option.domain.collection.service

import com.option.domain.collection.vo.RunStatus
import com.option.domain.market.entity.MarketSession
import com.option.domain.market.entity.StockDaily
import com.option.domain.market.repository.MarketSessionRepository
import com.option.domain.market.repository.StockDailyRepository
import com.option.domain.market.service.TradingCalendarService
import com.option.domain.market.util.MarketTime
import com.option.domain.market.vo.Feeds
import com.option.domain.model.service.ForwardReturnService
import com.option.domain.pipeline.job.StockJob
import com.option.support.FakeHttpApi.Reply
import com.option.support.IntegrationTest
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime

class StockBarCollectorTest : IntegrationTest() {
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var jobRunner: JobRunner
    @Autowired lateinit var stockJob: StockJob
    @Autowired lateinit var collector: StockBarCollector
    @Autowired lateinit var forwardReturnService: ForwardReturnService
    @Autowired lateinit var stockDaily: StockDailyRepository
    @Autowired lateinit var sessions: MarketSessionRepository
    @Autowired lateinit var tradingCalendarService: TradingCalendarService

    private val bars = "/v2/stocks/bars"
    private val last = LocalDate.of(2026, 10, 30)
    private val today = LocalDate.of(2026, 11, 2)

    @BeforeEach
    fun clean() {
        fakeAlpaca.reset()
        jdbc.execute("TRUNCATE forward_return, stock_daily, market_session RESTART IDENTITY CASCADE")
        sessions.saveAll(
            generateSequence(LocalDate.of(2026, 10, 1)) { it.plusDays(1) }.take(60).filter { it.dayOfWeek.value <= 5 }.map {
                MarketSession(
                    it,
                    it.atTime(LocalTime.of(9, 30)).atZone(MarketTime.ET).toInstant(),
                    it.atTime(LocalTime.of(16, 0)).atZone(MarketTime.ET).toInstant(),
                )
            }.toList(),
        )
    }

    private fun seed(date: LocalDate, close: Double, volumeAdj: Long? = null) {
        stockDaily.save(
            StockDaily(symbol = "AAA", sessionDate = date, feed = Feeds.SIP, openPrice = close, highPrice = close, lowPrice = close, closeRaw = 100.0, closeAdj = close, volume = 1000, tradeCount = null, vwap = null, volumeAdj = volumeAdj, receivedAt = Instant.now()),
        )
    }

    private fun reply(vararg bars: Pair<LocalDate, Double>, volume: Long = 5000) = Reply(
        body = """{"bars":{"AAA":[${bars.joinToString(",") { """{"t":"${it.first}T12:00:00Z","o":${it.second},"h":${it.second},"l":${it.second},"c":${it.second},"v":$volume}""" }}]},"next_page_token":null}""",
    )

    @Test
    fun `수정 종가가 바뀐 종목은 수익률을 전 기간 다시 쌓는다`() {
        val dates = generateSequence(last) { it.minusDays(1) }.filter { it.dayOfWeek.value <= 5 }.take(30).toList().reversed()
        dates.forEach { seed(it, 100.0) }
        forwardReturnService.rebuild("AAA", tradingCalendarService.calendar())
        fun r1(index: Int) = jdbc.queryForObject("select r1 from forward_return where symbol = 'AAA' and base_session = ?", Double::class.java, dates[index])
        assertThat(r1(9)).isEqualTo(0.0)

        // 날짜마다 한 번씩 부른다. 원시 봉, 수정 봉, 이력 다시 받기 순서다
        fakeAlpaca.once(bars, reply(last to 100.0))
        fakeAlpaca.once(bars, reply(last to 50.0))
        // 분할로 앞쪽 열 개의 수정 종가가 절반이 됐다
        fakeAlpaca.once(bars, reply(*dates.mapIndexed { i, d -> d to if (i < 10) 50.0 else 100.0 }.toTypedArray()))
        fakeAlpaca.on(bars, Reply(body = """{"bars":{},"next_page_token":null}"""))

        jobRunner.execute(jobRunner.start(stockJob, today))

        // 열 번째 기준일은 r20이 이미 차 있어서, 바뀐 종목으로 돌려주지 않으면 옛 값이 남는다
        assertThat(r1(9)).isEqualTo(1.0)
    }

    @Test
    fun `raw에만 있는 날짜는 all을 한 번 더 받아 보완한다`() {
        fakeAlpaca.once(bars, reply(last to 100.0))
        fakeAlpaca.once(bars, Reply(body = """{"bars":{},"next_page_token":null}"""))
        fakeAlpaca.once(bars, reply(last to 50.0))
        fakeAlpaca.on(bars, Reply(body = """{"bars":{},"next_page_token":null}"""))
        val context = jobRunner.start(stockJob, today)

        jobRunner.execute(context) { collector.collectSession(it, last.minusDays(1), null) }

        assertThat(fakeAlpaca.calls(bars)).isEqualTo(3)
        assertThat(context.counts()["stock_bar_gap_repaired"]).isEqualTo(1L)
        assertThat(context.counts()["stock_bar_gap"]).isNull()
        assertThat(stockDaily.findBySymbolOrderBySessionDate("AAA").map { it.closeAdj }).containsExactly(50.0)
    }

    private fun two(vararg symbols: String) = Reply(
        body = """{"bars":{${symbols.joinToString(",") { """"$it":[{"t":"${last}T12:00:00Z","o":1,"h":1,"l":1,"c":1,"v":10}]""" }}},"next_page_token":null}""",
    )

    @Test
    fun `편입 종목 중간 묶음이 실패해도 앞뒤 묶음에서 실제 추가된 종목만 재계산한다`() {
        val symbols = listOf("AAA", "BBB") + (3..200).map { "T$it" } + "CCC"
        seed(last, 1.0) // AAA는 이미 저장되어 있어 재계산할 필요가 없다.
        repeat(2) { fakeAlpaca.once(bars, two("AAA", "BBB")) }
        fakeAlpaca.once(bars, Reply(400))
        repeat(2) { fakeAlpaca.once(bars, two("CCC")) }
        val context = jobRunner.start(stockJob, today)
        var changed = emptySet<String>()

        val result = jobRunner.execute(context) {
            changed = collector.collectHistory(it, last, last, symbols, auxiliary = true)
        }

        assertThat(result.status).isEqualTo(RunStatus.PARTIAL)
        assertThat(context.auxFailed).isEqualTo(1)
        assertThat(context.symbolsFailed).isZero()
        assertThat(context.rowsWritten).isEqualTo(2L)
        assertThat(changed).containsExactlyInAnyOrder("BBB", "CCC")
        assertThat(stockDaily.findBySymbolOrderBySessionDate("BBB")).hasSize(1)
        assertThat(stockDaily.findBySymbolOrderBySessionDate("CCC")).hasSize(1)
    }

    @Test
    fun `보완 응답이 200이어도 일봉 누락이 남으면 짝이 맞는 행만 커밋하고 PARTIAL로 기록한다`() {
        fakeAlpaca.once(bars, two("AAA", "BBB", "CCC"))
        fakeAlpaca.once(bars, two("AAA"))
        fakeAlpaca.once(bars, two("BBB"))
        val context = jobRunner.start(stockJob, today)

        val result = jobRunner.execute(context) {
            collector.collectHistory(it, last, last, listOf("AAA", "BBB", "CCC"))
        }

        assertThat(result.status).isEqualTo(RunStatus.PARTIAL)
        assertThat(context.auxFailed).isEqualTo(1)
        assertThat(context.failures).hasSize(1)
        assertThat(context.symbolsFailed).isZero()
        assertThat(context.counts()["stock_bar_gap_repaired"]).isEqualTo(1L)
        assertThat(context.counts()["stock_bar_gap"]).isEqualTo(1L)
        assertThat(stockDaily.findBySymbolOrderBySessionDate("AAA")).hasSize(1)
        assertThat(stockDaily.findBySymbolOrderBySessionDate("BBB")).hasSize(1)
        assertThat(stockDaily.findBySymbolOrderBySessionDate("CCC")).isEmpty()
    }

    @Test
    fun `보완 요청이 실패해도 짝이 맞은 종목은 저장하고 부가 실패로 센다`() {
        fakeAlpaca.once(bars, two("AAA", "BBB"))
        fakeAlpaca.once(bars, two("AAA"))
        fakeAlpaca.once(bars, Reply(400))
        val context = jobRunner.start(stockJob, today)

        jobRunner.execute(context) { collector.collectHistory(it, last, last, listOf("AAA", "BBB")) }

        assertThat(context.symbolsFailed).isZero()
        assertThat(context.auxFailed).isEqualTo(1)
        assertThat(context.counts()["stock_bar_gap_repaired"]).isEqualTo(0L)
        assertThat(context.counts()["stock_bar_gap"]).isEqualTo(1L)
        assertThat(stockDaily.findBySymbolOrderBySessionDate("AAA")).hasSize(1)
        assertThat(stockDaily.findBySymbolOrderBySessionDate("BBB")).isEmpty()
    }

    @Test
    fun `raw 보완이 실패해도 adjusted 보완은 독립적으로 시도한다`() {
        // raw=AAA, all=BBB → 첫 보완(all AAA)은 실패, 둘째 보완(raw BBB)은 성공해야 한다
        fakeAlpaca.once(bars, two("AAA"))
        fakeAlpaca.once(bars, two("BBB"))
        fakeAlpaca.once(bars, Reply(400))
        fakeAlpaca.once(bars, two("BBB"))
        val context = jobRunner.start(stockJob, today)

        jobRunner.execute(context) { collector.collectHistory(it, last, last, listOf("AAA", "BBB")) }

        assertThat(fakeAlpaca.calls(bars)).isEqualTo(4)
        assertThat(context.auxFailed).isEqualTo(1)
        assertThat(context.auxOk).isEqualTo(1)
        assertThat(context.counts()["stock_bar_gap_repaired"]).isEqualTo(1L)
    }

    @Test
    fun `bars 필드가 없는 수집 응답은 정상 0건이 아니라 묶음 실패로 센다`() {
        fakeAlpaca.on(bars, Reply(body = "{}"))
        val context = jobRunner.start(stockJob, today)

        jobRunner.execute(context) { collector.collectHistory(it, last, last, listOf("AAA")) }

        assertThat(context.symbolsFailed).isEqualTo(1)
        assertThat(stockDaily.findBySymbolOrderBySessionDate("AAA")).isEmpty()
    }

    // 원시 봉, 수정 봉으로 종가 변동을 만들고 그 다음 호출(보정 요청)에 줄 응답만 바꿔 돌린다
    private fun driftRun(refresh: Reply): Pair<RunContext, List<String>> {
        seed(last, 100.0)
        fakeAlpaca.once(bars, reply(last to 100.0))
        fakeAlpaca.once(bars, reply(last to 50.0))
        fakeAlpaca.once(bars, refresh)
        fakeAlpaca.on(bars, Reply(body = """{"bars":{},"next_page_token":null}"""))
        val context = jobRunner.start(stockJob, today)
        var changed = emptyList<String>()
        jobRunner.execute(context) { changed = collector.collectSession(it, last.minusDays(1), null) }
        return context to changed
    }

    @Test
    fun `보정 요청이 실패해도 묶음은 성공으로 세고 변경 종목에 넣지 않는다`() {
        val (context, changed) = driftRun(Reply(400))

        assertThat(context.symbolsFailed).isZero()
        assertThat(context.auxFailed).isEqualTo(1)
        assertThat(changed).doesNotContain("AAA")
    }

    @Test
    fun `보정 응답 형식이 깨졌으면 부가 실패로 세고 정상 0건은 변경으로 센다`() {
        val (broken, brokenChanged) = driftRun(Reply(body = "{}"))
        assertThat(broken.auxFailed).isEqualTo(1)
        assertThat(brokenChanged).doesNotContain("AAA")

        clean()
        val (zero, zeroChanged) = driftRun(Reply(body = """{"bars":{},"next_page_token":null}"""))
        assertThat(zero.auxFailed).isZero()
        assertThat(zeroChanged).contains("AAA")
    }

    @Test
    fun `volume_adj는 응답에 있는 날짜만 채우고 없는 날짜는 비워 둔다`() {
        val days = listOf(last.minusDays(3), last.minusDays(2), last)
        days.forEach { seed(it, 100.0) }
        fakeAlpaca.on(bars, reply(days[0] to 100.0, days[1] to 100.0, volume = 7000))

        jobRunner.execute(jobRunner.start(stockJob, today)) { collector.fillVolumeAdj(it) }

        fun volumeAdj(date: LocalDate) = jdbc.queryForObject("select volume_adj from stock_daily where session_date = ?", Long::class.javaObjectType, date)
        assertThat(volumeAdj(days[0])).isEqualTo(7000)
        assertThat(volumeAdj(days[1])).isEqualTo(7000)
        assertThat(volumeAdj(days[2])).isNull()
    }
}
