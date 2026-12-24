package com.option.domain.collection.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.option.domain.collection.client.AlpacaClient
import com.option.domain.market.entity.MarketSession
import com.option.domain.market.repository.MarketSessionRepository
import com.option.domain.market.repository.MinuteBarJdbcRepository
import com.option.domain.market.service.TradingCalendarService
import com.option.domain.market.service.UniverseService
import com.option.domain.market.util.MarketTime
import com.option.domain.pipeline.job.MinuteBarJob
import com.option.domain.trading.TradingTestSupport
import com.option.global.properties.TradingProperties
import com.option.support.FakeHttpApi.Reply
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.springframework.beans.factory.annotation.Autowired
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset

class MinuteBarCollectorTest : TradingTestSupport() {
    @Autowired lateinit var alpaca: AlpacaClient
    @Autowired lateinit var sessions: MarketSessionRepository
    @Autowired lateinit var calendar: TradingCalendarService
    @Autowired lateinit var minuteBars: MinuteBarJdbcRepository
    @Autowired lateinit var jobRunner: JobRunner
    @Autowired lateinit var objectMapper: ObjectMapper
    @Autowired lateinit var job: MinuteBarJob

    private val path = "/v2/stocks/bars"
    private val registry = SimpleMeterRegistry()

    @BeforeEach
    fun resetAlpaca() = fakeAlpaca.reset()

    private fun et(text: String): Instant = LocalDateTime.parse(text).atZone(MarketTime.ET).toInstant()

    private fun tradingDay(day: String, close: String = "16:00") {
        sessions.save(MarketSession(LocalDate.parse(day), et("${day}T09:30"), et("${day}T$close")))
    }

    private fun collector(now: Instant, symbols: List<String> = listOf("AAA")): MinuteBarCollector =
        collector(Clock.fixed(now, ZoneOffset.UTC), symbols)

    private fun collector(clock: Clock, symbols: List<String> = listOf("AAA")): MinuteBarCollector {
        val universe = mock<UniverseService> { on { symbols() } doReturn symbols }
        return MinuteBarCollector(
            alpaca, universe, sessions, calendar, minuteBars, jobRunner, TradingProperties(), registry,
            clock, objectMapper,
        )
    }

    private fun context() = jobRunner.start(job, LocalDate.of(2026, 12, 21))

    private fun reply(vararg times: Instant, symbol: String = "AAA", price: String = "10") = Reply(
        body = """{"bars":{"$symbol":[${times.joinToString(",") { """{"t":"$it","o":$price,"h":$price,"l":$price,"c":$price,"v":1}""" }}]},"next_page_token":null}""",
    )

    private fun storedTimes(): List<Instant> = jdbc.query("SELECT bar_at FROM minute_bar ORDER BY bar_at") { rs, _ ->
        rs.getObject(1, OffsetDateTime::class.java).toInstant()
    }

    @Test
    fun `모든 묶음이 성공하면 한 번에 저장하고 워터마크와 지연을 남긴다`() {
        tradingDay("2026-12-21")
        val symbols = listOf("AAA") + (1..149).map { "T$it" }
        fakeAlpaca.once(path, reply(et("2026-12-21T09:43"), price = "12345678.123456"))
        fakeAlpaca.once(path, reply(et("2026-12-21T09:44"), symbol = "T100"))
        val context = context()

        val result = collector(et("2026-12-21T10:00"), symbols).collect(context)

        assertThat(fakeAlpaca.calls(path)).isEqualTo(2)
        assertThat(result.watermark).isEqualTo(et("2026-12-21T09:43"))
        assertThat(result.barsWritten).isEqualTo(2)
        assertThat(context.rowsWritten).isEqualTo(2)
        assertThat(context.symbolsOk).isEqualTo(150)
        assertThat(jdbc.queryForObject("SELECT open_price::text FROM minute_bar WHERE symbol = 'AAA'", String::class.java))
            .isEqualTo("12345678.123456")
        assertThat(registry.get("trading.minute_bar.delay.seconds").gauge().value()).isEqualTo(960.0)
    }

    @Test
    fun `묶음 하나라도 실패하면 한 행도 저장하지 않는다`() {
        tradingDay("2026-12-21")
        fakeAlpaca.once(path, reply(et("2026-12-21T09:43")))
        fakeAlpaca.once(path, Reply(400))

        assertThatThrownBy { collector(et("2026-12-21T10:00"), (1..150).map { "T$it" }).collect(context()) }
            .isInstanceOf(Exception::class.java)

        assertThat(count("minute_bar")).isZero()
    }

    @Test
    fun `재시작하면 저장된 마지막 봉 5분 전부터 지연 시각이나 마감 직전까지 받는다`() {
        tradingDay("2026-12-21")
        bar("AAA", et("2026-12-21T09:40"), "10")
        fakeAlpaca.on(path, Reply(body = """{"bars":{},"next_page_token":null}"""))

        collector(et("2026-12-21T10:30:45")).collect(context())
        assertThat(fakeAlpaca.queries.last()).contains("start=2026-12-21T14:35:00Z", "end=2026-12-21T15:14:00Z")

        collector(et("2026-12-21T17:00")).collect(context())
        assertThat(fakeAlpaca.queries.last()).contains("end=2026-12-21T20:59:00Z")

        bar("AAA", et("2026-12-21T15:59"), "10")
        val done = collector(et("2026-12-21T17:00")).collect(context())
        assertThat(fakeAlpaca.calls(path)).isEqualTo(3)
        assertThat(fakeAlpaca.queries.last()).contains("start=2026-12-21T20:54:00Z")
        assertThat(done.watermark).isEqualTo(et("2026-12-21T15:59"))
        assertThat(done.barsWritten).isZero()
    }

    @Test
    fun `접수 시점의 워터마크는 체결 가능 시각보다 앞이고 2분 뒤 실행에서 그 봉을 정산한다`() {
        tradingDay("2026-12-21")
        fakeAlpaca.on(path, Reply(body = """{"bars":{},"next_page_token":null}"""))
        fun watermark(at: String) = collector(et("2026-12-21T$at")).collect(context()).watermark

        assertThat(watermark("10:30:20")).isEqualTo(et("2026-12-21T10:13"))
        assertThat(watermark("10:31:00")).isEqualTo(et("2026-12-21T10:14"))
        assertThat(watermark("10:32:00")).isEqualTo(et("2026-12-21T10:15"))
    }

    @Test
    fun `늦게 도착한 앞 시각 봉은 다음 실행에서 저장한다`() {
        tradingDay("2026-12-21")
        fakeAlpaca.once(path, reply(et("2026-12-21T09:45")))
        fakeAlpaca.once(path, reply(et("2026-12-21T09:44"), et("2026-12-21T09:45")))

        collector(et("2026-12-21T10:01")).collect(context())
        val result = collector(et("2026-12-21T10:02")).collect(context())

        assertThat(result.barsWritten).isEqualTo(1)
        assertThat(storedTimes()).containsExactly(et("2026-12-21T09:44"), et("2026-12-21T09:45"))
    }

    @Test
    fun `수집이 멈추면 지연 게이지는 읽을 때마다 늘어난다`() {
        tradingDay("2026-12-21")
        var now = et("2026-12-21T10:00")
        val clock = mock<Clock> { on { instant() } doAnswer { now } }
        val collector = collector(clock)
        fun delay() = registry.get("trading.minute_bar.delay.seconds").gauge().value()
        assertThat(delay()).isEqualTo(-1.0)
        fakeAlpaca.once(path, reply(et("2026-12-21T09:44")))
        collector.collect(context())
        val before = delay()

        now = now.plusSeconds(1800)
        fakeAlpaca.once(path, Reply(400))
        assertThatThrownBy { collector.collect(context()) }.isInstanceOf(Exception::class.java)

        assertThat(delay()).isEqualTo(before + 1800)
    }

    @Test
    fun `오래 밀렸으면 보관하는 5거래일의 개장부터 받는다`() {
        listOf("14", "15", "16", "17", "18", "21").forEach { tradingDay("2026-12-$it") }
        bar("AAA", et("2026-12-14T09:31"), "10")
        fakeAlpaca.on(path, Reply(body = """{"bars":{},"next_page_token":null}"""))

        collector(et("2026-12-21T10:00")).collect(context())

        assertThat(fakeAlpaca.queries.last()).contains("start=2026-12-15T14:30:00Z")
    }

    @Test
    fun `정규장 밖과 휴장일 봉과 0 이하 가격은 버린다`() {
        tradingDay("2026-12-23")
        tradingDay("2026-12-24", close = "13:00")
        val kept = listOf(et("2026-12-23T09:30"), et("2026-12-23T15:59"), et("2026-12-24T12:59"))
        val dropped = listOf(et("2026-12-23T09:29"), et("2026-12-23T16:00"), et("2026-12-24T13:00"), et("2026-12-25T10:00"))
        fakeAlpaca.once(
            path,
            Reply(
                body = """{"bars":{"AAA":[${(kept + dropped).joinToString(",") { """{"t":"$it","o":10,"h":10,"l":10,"c":10,"v":1}""" }}],""" +
                    """"BBB":[{"t":"${et("2026-12-24T10:00")}","o":0,"h":10,"l":10,"c":10,"v":1}]},"next_page_token":null}""",
            ),
        )

        collector(et("2026-12-24T18:00")).collect(context())

        assertThat(storedTimes()).containsExactlyElementsOf(kept)
        assertThat(registry.get("trading.minute_bar.invalid_price").counter().count()).isEqualTo(1.0)
    }

    // 시가 10, 종가 11인 1분 간격 봉. fields는 나머지 값이다
    private fun replyBars(fields: List<String>) {
        val bars = fields.mapIndexed { minute, rest ->
            """{"t":"${et("2026-12-21T09:30").plusSeconds(minute * 60L)}",$rest}"""
        }
        fakeAlpaca.once(path, Reply(body = """{"bars":{"AAA":[${bars.joinToString(",")}]},"next_page_token":null}"""))
    }

    private fun storedOhlcv(): List<String> = jdbc.queryForList(
        "SELECT concat_ws(',', open_price, high_price, low_price, close_price, volume) FROM minute_bar ORDER BY bar_at",
        String::class.java,
    )

    private fun ohlcv(high: String, low: String, volume: Long) = "10.000000,$high,$low,11.000000,$volume"

    private fun invalidPriceCount() = registry.get("trading.minute_bar.invalid_price").counter().count()

    @Test
    fun `OHLCV를 저장하고 고가·저가·거래량이 잘못된 값은 보정해 저장한다`() {
        tradingDay("2026-12-21")
        val noHigh = ohlcv("11.000000", "9.000000", 1)
        val noLow = ohlcv("13.000000", "10.000000", 1)
        fun volume(value: Long) = ohlcv("13.000000", "9.000000", value)
        val cases = listOf(
            """"h":12.5,"l":9.25,"v":3000000000""" to ohlcv("12.500000", "9.250000", 3_000_000_000),
            """"l":9,"v":1""" to noHigh, // h 없음
            """"h":"13","l":9,"v":1""" to noHigh,
            """"h":10.5,"l":9,"v":1""" to noHigh, // h < 종가
            """"h":13,"v":1""" to noLow, // l 없음
            """"h":13,"l":10.5,"v":1""" to noLow, // l > 시가
            """"h":13,"l":0,"v":1""" to noLow,
            """"h":13,"l":9""" to volume(0), // v 없음
            """"h":13,"l":9,"v":-1""" to volume(0),
            """"h":13,"l":9,"v":"1"""" to volume(0),
            """"h":13,"l":9,"v":1.5""" to volume(1),
        )
        replyBars(cases.map { """"o":10,"c":11,${it.first}""" })

        val result = collector(et("2026-12-21T10:00")).collect(context())

        assertThat(result.barsWritten).isEqualTo(cases.size)
        assertThat(storedOhlcv()).containsExactlyElementsOf(cases.map { it.second })
        assertThat(invalidPriceCount()).isZero()
    }

    @Test
    fun `고가 재수집은 기존 시가와 종가를 만족하는 첫 정상값만 반영한다`() {
        tradingDay("2026-12-21")
        val now = et("2026-12-21T10:00")
        fun collect(fields: String): Int {
            replyBars(listOf(fields))
            return collector(now).collect(context()).barsWritten
        }
        assertThat(collect(""""o":10,"c":11,"l":9,"v":1""")).isEqualTo(1)
        assertThat(collect(""""o":9,"c":10,"h":10.5,"l":8,"v":2""")).isZero()
        assertThat(collect(""""o":10,"c":11,"h":13,"l":8,"v":2""")).isEqualTo(1)
        assertThat(collect(""""o":10,"c":11,"l":7,"v":3""")).isZero()
        assertThat(collect(""""o":10,"c":11,"h":14,"l":7,"v":3""")).isZero()

        assertThat(storedOhlcv()).containsExactly(ohlcv("13.000000", "9.000000", 1))
    }

    @Test
    fun `DB 범위를 벗어난 가격은 그 봉만 버린다`() {
        tradingDay("2026-12-21")
        replyBars(
            listOf(
                """"o":10,"c":11,"h":12,"l":9,"v":1""",
                """"o":0.0000001,"c":11,"h":12,"l":9,"v":1""",
                """"o":10,"c":1000000000000,"h":12,"l":9,"v":1""",
                """"o":10,"c":11,"h":1000000000000,"l":9,"v":1""",
            ),
        )

        collector(et("2026-12-21T10:00")).collect(context())

        assertThat(storedOhlcv())
            .containsExactly(ohlcv("12.000000", "9.000000", 1), ohlcv("11.000000", "9.000000", 1))
        assertThat(invalidPriceCount()).isEqualTo(2.0)
    }

    @Test
    fun `보관 기간은 최근 5거래일이다`() {
        val days = listOf("14", "15", "16", "17", "18", "21").map { "2026-12-$it" }
        days.forEach {
            tradingDay(it)
            bar("AAA", et("${it}T10:00"), "10")
        }

        val deleted = collector(et("2026-12-21T17:00")).pruneOldBars(context(), LocalDate.of(2026, 12, 21))

        assertThat(deleted).isEqualTo(1)
        assertThat(storedTimes()).containsExactlyElementsOf(days.drop(1).map { et("${it}T10:00") })
    }
}
