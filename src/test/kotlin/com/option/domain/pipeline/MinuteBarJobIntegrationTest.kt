package com.option.domain.pipeline

import com.fasterxml.jackson.databind.ObjectMapper
import com.option.domain.collection.client.AlpacaClient
import com.option.domain.collection.service.JobResult
import com.option.domain.collection.service.JobRunner
import com.option.domain.collection.service.MinuteBarCollector
import com.option.domain.collection.vo.RunStatus
import com.option.domain.market.entity.MarketSession
import com.option.domain.market.repository.MarketSessionRepository
import com.option.domain.market.repository.MinuteBarJdbcRepository
import com.option.domain.market.service.TradingCalendarService
import com.option.domain.market.service.UniverseService
import com.option.domain.pipeline.job.MinuteBarJob
import com.option.domain.trading.T0
import com.option.domain.trading.TradingTestSupport
import com.option.domain.trading.buy
import com.option.domain.trading.dto.OrderCommand
import com.option.domain.trading.repository.FillJdbcRepository
import com.option.domain.trading.service.TradingSymbolCache
import com.option.domain.trading.vo.OrderType
import com.option.global.properties.TradingProperties
import com.option.support.FakeHttpApi.Reply
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.springframework.beans.factory.annotation.Autowired
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import javax.sql.DataSource

class MinuteBarJobIntegrationTest : TradingTestSupport() {
    @Autowired lateinit var alpaca: AlpacaClient
    @Autowired lateinit var sessions: MarketSessionRepository
    @Autowired lateinit var calendar: TradingCalendarService
    @Autowired lateinit var minuteBars: MinuteBarJdbcRepository
    @Autowired lateinit var jobRunner: JobRunner
    @Autowired lateinit var objectMapper: ObjectMapper
    @Autowired lateinit var symbolCache: TradingSymbolCache
    @Autowired lateinit var fills: FillJdbcRepository
    @Autowired lateinit var dataSource: DataSource

    private val path = "/v2/stocks/bars"
    private val today = LocalDate.of(2026, 12, 21)

    private val afterClose = Instant.parse("2026-12-21T21:20:00Z")

    @BeforeEach
    fun prepare() {
        fakeAlpaca.reset()
        listOf(14, 15, 16, 17, 18, 21, 22).forEach {
            val day = LocalDate.of(2026, 12, it)
            sessions.save(MarketSession(day, Instant.parse("${day}T14:30:00Z"), Instant.parse("${day}T21:00:00Z")))
        }
        account(1)
        accept(buy(1, 1_000), buy(1, 500, "ZZZ"))
        bar("AAA", Instant.parse("2026-12-14T15:00:00Z"), "10")
    }

    private fun job(now: Instant = afterClose): MinuteBarJob {
        val universe = mock<UniverseService> { on { symbols() } doReturn listOf("AAA") }
        val collector = MinuteBarCollector(
            alpaca, universe, sessions, calendar, minuteBars, jobRunner, TradingProperties(), SimpleMeterRegistry(),
            Clock.fixed(now, ZoneOffset.UTC), objectMapper,
        )
        return MinuteBarJob(collector, engine, symbolCache, jobRunner, fills)
    }

    private fun bars(vararg prices: Pair<Instant, Int>, symbol: String = "AAA") = Reply(
        body = """{"bars":{"$symbol":[${prices.joinToString(",") { (at, price) -> """{"t":"$at","o":$price,"h":$price,"l":$price,"c":$price,"v":1}""" }}]},""" +
            """"next_page_token":null}""",
    )

    private fun run(now: Instant): JobResult {
        val job = job(now)
        return jobRunner.execute(jobRunner.start(job, today))
    }

    private fun row(command: OrderCommand) =
        jdbc.queryForMap("SELECT * FROM trade_order WHERE client_order_id = ?", command.clientOrderId)

    private fun cash(accountId: Long) =
        repository.findAccountWithPositions(accountId)!!.let { it.cashAvailableCents to it.cashReservedCents }

    // 월요일 15:59부터 유효한 주문
    private fun lastMinuteOrder(): OrderCommand {
        account(2)
        return buy(2, 1_000, at = Instant.parse("2026-12-21T20:58:00Z")).also { accept(it) }
    }

    // 화요일 10:30 ET
    private val tuesday = Instant.parse("2026-12-22T15:30:00Z")

    @Test
    fun `전 거래일 봉이 없던 주문은 다음 날 봉으로 체결하지 않고 만료한다`() {
        val order = lastMinuteOrder()
        fakeAlpaca.on(path, bars(Instant.parse("2026-12-22T14:31:00Z") to 10))

        assertThat(run(tuesday).status).isEqualTo(RunStatus.SUCCESS)

        assertThat(row(order)["status"]).isEqualTo("EXPIRED")
        assertThat(cash(2)).isEqualTo(100_000L to 0L)
        assertReconciled()
    }

    @Test
    fun `전 거래일 봉이 다음 날 도착하면 그 가격으로 체결한다`() {
        val order = lastMinuteOrder()
        fakeAlpaca.on(path, bars(Instant.parse("2026-12-21T20:59:00Z") to 7, Instant.parse("2026-12-22T14:31:00Z") to 10))

        run(tuesday)

        assertThat(row(order)["status"]).isEqualTo("FILLED")
        assertThat(row(order)["fill_price"].toString()).isEqualTo("7.000000")
        assertReconciled()
    }

    @Test
    fun `금요일 마감 뒤 주문은 월요일 봉에 체결한다`() {
        account(2)
        val order = buy(2, 1_000, at = Instant.parse("2026-12-18T21:05:00Z"))
        accept(order)
        fakeAlpaca.on(path, bars(Instant.parse("2026-12-21T14:30:00Z") to 10))

        run(Instant.parse("2026-12-21T15:30:00Z"))

        assertThat(row(order)["status"]).isEqualTo("FILLED")
        assertReconciled()
    }

    @Test
    fun `한 종목의 마감 봉만 먼저 와도 다른 종목의 마감 봉을 유예 시간까지 기다린다`() {
        val lastBar = Instant.parse("2026-12-21T20:59:00Z")
        fakeAlpaca.once(path, bars(lastBar to 10))
        run(Instant.parse("2026-12-21T21:15:00Z"))
        assertThat(count("trade_order WHERE status = 'OPEN'")).isEqualTo(2)

        fakeAlpaca.once(path, bars(lastBar to 7, symbol = "ZZZ"))
        run(afterClose)

        assertThat(jdbc.queryForList("SELECT status FROM trade_order ORDER BY symbol", String::class.java))
            .containsExactly("FILLED", "FILLED")
        assertThat(jdbc.queryForObject("SELECT fill_price::text FROM trade_order WHERE symbol = 'ZZZ'", String::class.java))
            .isEqualTo("7.000000")
        assertReconciled()
    }

    @Test
    fun `마감 봉이 16시 18분에 와도 만료하지 않고 체결하며 봉이 없으면 16시 20분에 만료한다`() {
        val order = lastMinuteOrder()
        accept(buy(2, 500, "ZZZ", at = Instant.parse("2026-12-21T20:58:00Z")))
        fakeAlpaca.on(path, bars())
        run(Instant.parse("2026-12-21T21:16:00Z"))
        run(Instant.parse("2026-12-21T21:17:00Z"))
        assertThat(row(order)["status"]).isEqualTo("OPEN")

        fakeAlpaca.once(path, bars(Instant.parse("2026-12-21T20:59:00Z") to 7))
        run(Instant.parse("2026-12-21T21:18:00Z"))
        assertThat(row(order)["status"]).isEqualTo("FILLED")
        assertThat(row(order)["fill_price"].toString()).isEqualTo("7.000000")

        run(Instant.parse("2026-12-21T21:19:00Z"))
        assertThat(count("trade_order WHERE status = 'EXPIRED'")).isZero()
        run(afterClose)
        assertThat(count("trade_order WHERE symbol = 'ZZZ' AND status = 'EXPIRED'")).isEqualTo(2)
        assertReconciled()
    }

    @Test
    fun `마감 봉의 보정 저가를 재수집으로 고치고 지정가를 체결한다`() {
        account(2)
        val lastBar = Instant.parse("2026-12-21T20:59:00Z")
        val order = buy(2, 900, at = lastBar.minusSeconds(60)).copy(orderType = OrderType.LIMIT, limitPrice = BigDecimal("9"))
        accept(order)
        fakeAlpaca.once(path, Reply(body =
            """{"bars":{"AAA":[{"t":"$lastBar","o":10,"h":10,"c":10,"v":1}]},"next_page_token":null}""",
        ))
        run(lastBar.plusSeconds(16 * 60))
        assertThat(row(order)["status"]).isEqualTo("OPEN")

        fakeAlpaca.once(path, Reply(body =
            """{"bars":{"AAA":[{"t":"$lastBar","o":10,"h":11,"l":8,"c":10,"v":1}]},"next_page_token":null}""",
        ))
        assertThat(run(lastBar.plusSeconds(17 * 60)).status).isEqualTo(RunStatus.SUCCESS)

        val stored = minuteBars.findBars("AAA", lastBar).single()
        assertThat(stored.lowPrice).isEqualByComparingTo("8")
        assertThat(stored.lowReported).isTrue()
        assertThat(stored.highPrice).isEqualByComparingTo("10")
        assertThat(row(order)["status"]).isEqualTo("FILLED")
        assertThat(row(order)["fill_price"].toString()).isEqualTo("9.000000")
        assertReconciled()
    }

    @Test
    fun `늦게 도착한 앞 시각 봉으로 체결한다`() {
        val firstBar = Instant.parse("2026-12-21T14:44:00Z")
        account(2)
        val order = buy(2, 1_000, at = firstBar.minusSeconds(60))
        accept(order)
        fakeAlpaca.once(path, bars(firstBar.plusSeconds(60) to 10))
        run(firstBar.plusSeconds(17 * 60))
        assertThat(row(order)["status"]).isEqualTo("OPEN")

        fakeAlpaca.once(path, bars(firstBar to 7))
        run(firstBar.plusSeconds(21 * 60))

        assertThat(row(order)["status"]).isEqualTo("FILLED")
        assertThat(row(order)["fill_price"].toString()).isEqualTo("7.000000")
        assertReconciled()
    }

    @Test
    fun `계좌 하나가 실패하면 PARTIAL이고 다른 계좌는 체결한다`() {
        account(2)
        val other = buy(2, 1_000)
        accept(other)
        fakeAlpaca.on(path, bars(T0.plusSeconds(60) to 10))

        dataSource.connection.use {
            it.autoCommit = false
            it.createStatement().execute("SELECT 1 FROM trading_account WHERE account_id = 1 FOR UPDATE")
            try {
                assertThat(run(afterClose).status).isEqualTo(RunStatus.PARTIAL)
            } finally {
                it.rollback()
            }
        }

        assertThat(row(other)["status"]).isEqualTo("FILLED")
        assertReconciled()
    }

    @Test
    fun `계좌 정산이 실패하면 보관 기간이 지난 체결 후보도 삭제하지 않는다`() {
        account(2)
        val oldBar = Instant.parse("2026-12-14T15:00:00Z")
        val order = buy(2, 1_000, at = oldBar.minusSeconds(60))
        accept(order)
        bar("AAA", oldBar.minusSeconds(60), "10")
        bar("OTHER", oldBar, "10")
        fakeAlpaca.on(path, bars())

        dataSource.connection.use {
            it.autoCommit = false
            it.createStatement().execute("SELECT 1 FROM trading_account WHERE account_id = 2 FOR UPDATE")
            try {
                assertThat(run(afterClose).status).isEqualTo(RunStatus.PARTIAL)
                assertThat(row(order)["status"]).isEqualTo("OPEN")
                assertThat(count("minute_bar WHERE symbol = 'AAA'")).isEqualTo(2)
                assertThat(count("minute_bar WHERE symbol = 'OTHER'")).isZero()
            } finally {
                it.rollback()
            }
        }

        run(afterClose)
        assertThat(row(order)["status"]).isEqualTo("FILLED")
        assertThat(count("minute_bar")).isZero()
        assertReconciled()
    }

    @Test
    fun `유니버스 밖의 보유 종목도 분봉을 요청한다`() {
        account(2)
        accept(buy(2, 1_000, "QQQ"))
        bar("QQQ", T0.plusSeconds(60), "10")
        engine.fill(T0.plusSeconds(600))
        fakeAlpaca.on(path, bars())

        run(afterClose)

        assertThat(fakeAlpaca.queries.last()).contains("QQQ")
        assertReconciled()
    }

    @Test
    fun `수집한 봉으로 체결하고 마감이면 남은 주문을 만료하고 오래된 봉을 지운다`() {
        fakeAlpaca.on(path, bars(T0.plusSeconds(60) to 10, Instant.parse("2026-12-21T20:59:00Z") to 10))
        val job = job()
        val context = jobRunner.start(job, today)

        val result = jobRunner.execute(context)

        // background라서 Slack에 알리지 않는다
        assertThat(job.background).isTrue()
        assertThat(job.name).isEqualTo("minute-bar")
        assertThat(result.status).isEqualTo(RunStatus.SUCCESS)
        assertThat(context.counts()).containsEntry("orders_filled", 1L).containsEntry("orders_expired", 1L)
        assertThat(jdbc.queryForList("SELECT status FROM trade_order ORDER BY symbol", String::class.java))
            .containsExactly("FILLED", "EXPIRED")
        assertThat(count("minute_bar")).isEqualTo(2)
        assertReconciled()
    }

    @Test
    fun `수집이 실패하면 체결도 만료도 하지 않는다`() {
        fakeAlpaca.on(path, Reply(400))
        val job = job()

        val result = jobRunner.execute(jobRunner.start(job, today))

        assertThat(result.status).isEqualTo(RunStatus.FAILED)
        assertThat(count("trade_order WHERE status = 'OPEN'")).isEqualTo(2)
        assertReconciled()
    }
}
