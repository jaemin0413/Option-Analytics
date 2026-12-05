package com.option.domain.collection.service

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
