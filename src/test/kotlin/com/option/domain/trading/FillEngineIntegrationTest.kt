package com.option.domain.trading

import com.option.domain.market.entity.MarketSession
import com.option.domain.market.entity.StockDaily
import com.option.domain.market.repository.MarketSessionRepository
import com.option.domain.market.repository.StockDailyRepository
import com.option.domain.model.calculator.ta.Grade
import com.option.domain.model.entity.Publication
import com.option.domain.model.entity.TaScore
import com.option.domain.model.repository.PublicationRepository
import com.option.domain.model.repository.TaScoreBatchRepository
import com.option.domain.model.vo.PublicationStatus
import com.option.domain.trading.dto.OrderCommand
import com.option.domain.trading.engine.EngineResult
import com.option.domain.trading.repository.FillJdbcRepository
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.jdbc.BadSqlGrammarException
import java.sql.SQLException
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

class FillEngineIntegrationTest : TradingTestSupport() {
    @Autowired lateinit var publications: PublicationRepository
    @Autowired lateinit var taScores: TaScoreBatchRepository
    @Autowired lateinit var stockDaily: StockDailyRepository
    @Autowired lateinit var dataSource: DataSource
    @Autowired lateinit var fills: FillJdbcRepository
    @Autowired lateinit var sessions: MarketSessionRepository

    private val later = T0.plusSeconds(3600)

    private fun row(command: OrderCommand): Map<String, Any?> =
        jdbc.queryForMap("SELECT * FROM trade_order WHERE client_order_id = ?", command.clientOrderId)

    private fun cash(accountId: Long): Pair<Long, Long> =
        repository.findAccountWithPositions(accountId)!!.let { it.cashAvailableCents to it.cashReservedCents }

    private fun positions(accountId: Long) = repository.findAccountWithPositions(accountId)!!.positions

    @Test
    fun `워커 둘이 함께 돌아도 불량 계좌 하나만 남기고 모두 체결한다`() {
        val accounts = 1L..40L
        account(*accounts.toList().toLongArray())
        accept(*accounts.map { buy(it, 1_000) }.toTypedArray())
        bar("AAA", T0.plusSeconds(60), "10")
        val pool = Executors.newFixedThreadPool(2)
        val start = CyclicBarrier(2)

        val results = try {
            (1..2).map {
                pool.submit<EngineResult> {
                    start.await()
                    engine.fill(later) { id -> check(id != 13L) { "poisoned" } }
                }
            }.map { it.get(60, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }

        assertThat(results.flatMap { it.failedAccountIds }.toSet()).containsExactly(13L)
        assertThat(results.sumOf { it.filled }).isEqualTo(39)
        assertThat(jdbc.queryForList("SELECT account_id FROM trade_order WHERE status <> 'FILLED'", Long::class.java)).containsExactly(13L)
        assertThat(cash(13)).isEqualTo(99_000L to 1_000L)
        assertReconciled()
    }

    @Test
    fun `매수 반올림은 남은 돈을 돌려주고 0원 체결은 거절한다`() {
        account(1)
        val refunded = buy(1, 100)
        val zero = buy(1, 100, "BBB")
        accept(refunded, zero)
        bar("AAA", T0.plusSeconds(60), "7000")
        bar("BBB", T0.plusSeconds(60), "2000000")

        engine.fill(later)

        // trunc(1/7000, 6) = 0.000142, 0.000142 * 7000 = 99.4센트
        assertThat(row(refunded)["fill_quantity"].toString()).isEqualTo("0.000142")
        assertThat(row(refunded)["fill_cents"]).isEqualTo(99L)
        assertThat(row(zero)["status"]).isEqualTo("REJECTED")
        assertThat(row(zero)["reject_reason"]).isEqualTo("ZERO_FILL")
        assertThat(cash(1)).isEqualTo(99_901L to 0L)
        assertThat(count("cash_ledger WHERE event_type = 'CANCEL_RELEASE'")).isEqualTo(1)
        assertThat(count("cash_ledger WHERE event_type = 'FILL_BUY'")).isEqualTo(1)
        assertThat(count("trade_lot")).isEqualTo(1)
        assertReconciled()
    }

    @Test
    fun `매도는 lot을 먼저 산 순서로 쓰고 다 쓴 lot은 남은 원가를 전부 가져간다`() {
        account(1)
        accept(buy(1, 1_000))
        accept(buy(1, 1_000, at = T0.plusSeconds(600)))
        bar("AAA", T0.plusSeconds(60), "3")
        bar("AAA", T0.plusSeconds(660), "7")
        engine.fill(T0.plusSeconds(900))

        val t1 = T0.plusSeconds(1800)
        val partial = sell(1, "4", at = t1)
        accept(partial)
        bar("AAA", t1.plusSeconds(60), "10")
        engine.fill(t1.plusSeconds(600))

        fun lots() = jdbc.queryForList("SELECT * FROM trade_lot ORDER BY order_id").map {
            listOf(it["remaining_quantity"].toString(), it["remaining_cost_cents"], it["realized_cents"])
        }
        assertThat(row(partial)["fill_cents"]).isEqualTo(4_000L)
        // lot1: 3.333333주 원가 1000, 대금 3333. lot2: 0.666667주 원가 466, 대금 667
        assertThat(lots()).containsExactly(listOf("0.000000", 0L, 2_333L), listOf("0.761904", 534L, 201L))
        assertReconciled()

        val t2 = T0.plusSeconds(3600)
        accept(sell(1, "0.761904", at = t2))
        bar("AAA", t2.plusSeconds(60), "1")
        engine.fill(t2.plusSeconds(600))

        assertThat(lots()).containsExactly(listOf("0.000000", 0L, 2_333L), listOf("0.000000", 0L, -257L))
        // 실현 손익 합 = 매도 대금 4076 - 원가 2000
        assertThat(positions(1)).isEmpty()
        assertThat(cash(1)).isEqualTo(100_000L - 2_000 + 4_076 to 0L)
        assertReconciled()
    }

    @Test
    fun `같은 실행에서 산 lot이 더 이르면 같은 실행의 매도가 먼저 쓴다`() {
        account(1)
        val held = buy(1, 1_000, at = T0.plusSeconds(600))
        accept(held)
        bar("AAA", T0.plusSeconds(660), "20")
        engine.fill(T0.plusSeconds(900))

        // 늦게 도착한 앞 시각 분봉으로 사는 lot은 대기열 맨 앞에 선다
        val earlier = buy(1, 1_000)
        val t1 = T0.plusSeconds(1800)
        accept(earlier, sell(1, "0.5", at = t1))
        bar("AAA", T0.plusSeconds(60), "10")
        bar("AAA", t1.plusSeconds(60), "30")

        assertThat(engine.fill(t1.plusSeconds(600)).filled).isEqualTo(2)

        fun lot(command: OrderCommand) = jdbc.queryForMap("SELECT * FROM trade_lot WHERE order_id = ?", row(command)["id"])
            .let { listOf(it["remaining_quantity"].toString(), it["remaining_cost_cents"], it["realized_cents"]) }
        assertThat(lot(earlier)).containsExactly("0.500000", 500L, 1_000L)
        assertThat(lot(held)).containsExactly("0.500000", 1_000L, 0L)
        assertReconciled()
    }

    private fun publish(publishedAt: Instant, day: Int, grades: Map<String, Grade>): Long {
        val publication = publications.save(
            Publication(
                sessionDate = LocalDate.of(2026, 12, day),
                modelVersion = "composite-v1",
                status = PublicationStatus.PUBLISHED,
                publishedAt = publishedAt,
            ),
        )
        taScores.insertAll(grades.map { (symbol, grade) -> score(publication.publicationId!!, symbol, grade) })
        return publication.publicationId!!
    }

    private fun score(publicationId: Long, symbol: String, grade: Grade) = TaScore(
        publicationId = publicationId, symbol = symbol, score = 0.0, rawScore = 0.0, factor = 1.0, grade = grade,
        validCount = 0, upCount = 0, neutralCount = 0, downCount = 0, split = false, rulesVersion = "r1", calibVersion = "c1",
        trend = null, momentum = null, volatility = null, volume = null, levels = null, positioning = null, options = null, market = null,
        events = emptyList(), wallPublicationId = null, wallPut = null, wallCall = null,
        votes = emptyMap(), values = emptyMap(), extras = emptyMap(),
    )

    @Test
    fun `시그널은 접수 시각에 공개돼 있던 발표의 등급으로 정한다`() {
        account(1, 2)
        val symbols = listOf("AAA", "BBB", "CCC", "DDD")
        symbols.forEach { bar(it, T0.plusSeconds(60), "10") }
        accept(buy(1, 10_000, "AAA"), buy(1, 10_000, "BBB"))
        engine.fill(later)
        val published = publish(T0.plusSeconds(100), 18, mapOf("AAA" to Grade.UP, "BBB" to Grade.STRONG_DOWN, "CCC" to Grade.NEUTRAL))
        // 접수 뒤에 나온 발표는 보지 않는다
        publish(T0.plusSeconds(500), 21, symbols.associateWith { Grade.STRONG_DOWN })
        val t1 = T0.plusSeconds(200)
        symbols.forEach { bar(it, t1.plusSeconds(60), "10") }
        val orders = listOf(
            buy(1, 100, "AAA", t1), buy(1, 100, "BBB", t1), sell(1, "1", "AAA", t1), sell(1, "1", "BBB", t1),
            buy(1, 100, "CCC", t1), buy(1, 100, "DDD", t1),
        )
        val early = buy(2, 100, "AAA")
        accept(*(orders + early).toTypedArray())

        engine.fill(later)

        assertThat(orders.map { row(it)["signal"] })
            .containsExactly("FOLLOW", "CONTRARIAN", "CONTRARIAN", "FOLLOW", "NEUTRAL", "NEUTRAL")
        assertThat(orders.map { row(it)["publication_id"] }).containsOnly(published)
        assertThat(row(early)["signal"]).isEqualTo("NEUTRAL")
        assertThat(row(early)["publication_id"]).isNull()
        assertReconciled()
    }

    @Test
    fun `지연 발표가 있어도 시그널은 가장 최근 거래일의 발표로 정한다`() {
        account(1)
        val latest = publish(T0.minusSeconds(200), 21, mapOf("AAA" to Grade.UP))
        publish(T0.minusSeconds(100), 18, mapOf("AAA" to Grade.STRONG_DOWN))
        val order = buy(1, 100)
        accept(order)
        bar("AAA", T0.plusSeconds(60), "10")

        engine.fill(later)

        assertThat(row(order)["signal"]).isEqualTo("FOLLOW")
        assertThat(row(order)["publication_id"]).isEqualTo(latest)
    }

    private fun previousClose100(vararg symbols: String) = symbols.forEach {
        stockDaily.save(
            StockDaily(
                symbol = it, sessionDate = LocalDate.of(2026, 12, 18), feed = "sip", openPrice = 100.0, highPrice = 100.0,
                lowPrice = 100.0, closeRaw = 100.0, closeAdj = 50.0, volume = 1, tradeCount = null, vwap = null, receivedAt = T0,
            ),
        )
    }

    @Test
    fun `분할 판정은 주문별 체결 봉이 아니라 당일 첫 봉으로 한다`() {
        account(1)
        previousClose100("AAA", "BBB")
        val held = listOf(buy(1, 100, "AAA"), buy(1, 100, "AAA", T0.plusSeconds(60)))
        val normal = buy(1, 100, "BBB", T0.plusSeconds(60))
        accept(*(held + normal).toTypedArray())
        bar("AAA", T0.plusSeconds(60), "60")
        bar("AAA", T0.plusSeconds(120), "61")
        bar("BBB", T0.plusSeconds(60), "90")
        bar("BBB", T0.plusSeconds(120), "55")

        val result = engine.fill(later)

        assertThat(result.splitGuardSkipped).isEqualTo(2)
        assertThat(held.map { row(it)["status"] }).containsOnly("OPEN")
        assertThat(row(normal)["status"]).isEqualTo("FILLED")
        assertThat(row(normal)["fill_price"].toString()).isEqualTo("55.000000")
        assertReconciled()
    }

    @Test
    fun `전일 종가와 40퍼센트 이상 벌어지면 체결을 보류한다`() {
        account(1)
        previousClose100("AAA", "BBB")
        val split = buy(1, 100, "AAA")
        val normal = buy(1, 100, "BBB")
        accept(split, normal)
        bar("AAA", T0.plusSeconds(60), "60")
        bar("BBB", T0.plusSeconds(60), "60.01")

        val result = engine.fill(later)

        assertThat(result.splitGuardSkipped).isEqualTo(1)
        assertThat(row(split)["status"]).isEqualTo("OPEN")
        assertThat(row(normal)["status"]).isEqualTo("FILLED")
        assertReconciled()
    }

    private fun close(date: Int, price: Double) = stockDaily.save(
        StockDaily(
            symbol = "AAA", sessionDate = LocalDate.of(2026, 12, date), feed = "sip", openPrice = price, highPrice = price,
            lowPrice = price, closeRaw = price, closeAdj = price, volume = 1, tradeCount = null, vwap = null, receivedAt = T0,
        ),
    )

    @Test
    fun `분할이 의심된 종목은 해제할 때까지 다음 거래일에도 보류한다`() {
        account(1)
        previousClose100("AAA")
        val first = buy(1, 100)
        accept(first)
        bar("AAA", T0.plusSeconds(60), "50")
        assertThat(engine.fill(later).splitGuardSkipped).isEqualTo(1)
        assertThat(jdbc.queryForMap("SELECT * FROM trading_symbol_halt").let {
            listOf(it["symbol"], it["reason"], it["detected_date"].toString(), it["reference_price"].toString(), it["observed_price"].toString())
        }).containsExactly("AAA", "SPLIT_SUSPECTED", "2026-12-21", "100.000000", "50.000000")
        engine.expireOrders(later)

        // 다음 거래일에는 전일 종가가 맞아도 정지라 보류한다
        val nextDay = T0.plusSeconds(86_400)
        close(21, 50.0)
        val second = buy(1, 100, at = nextDay)
        accept(second)
        bar("AAA", nextDay.plusSeconds(60), "50")
        assertThat(engine.fill(nextDay.plusSeconds(600)).splitGuardSkipped).isEqualTo(1)
        assertThat(row(second)["status"]).isEqualTo("OPEN")

        assertThat(fills.releaseHalt("AAA")).isTrue()
        assertThat(fills.releaseHalt("AAA")).isFalse()
        assertThat(engine.fill(nextDay.plusSeconds(600)).filled).isEqualTo(1)
        assertThat(row(second)["status"]).isEqualTo("FILLED")
        assertThat(row(first)["status"]).isEqualTo("EXPIRED")
        assertReconciled()
    }

    @Test
    fun `분할 정지로 보류한 주문은 분봉이 있어도 마감에 만료하고 예약을 푼다`() {
        account(1)
        previousClose100("AAA")
        accept(buy(1, 1_000))
        bar("AAA", T0.plusSeconds(60), "100")
        engine.fill(later)

        val nextDay = T0.plusSeconds(86_400)
        close(21, 100.0)
        val held = listOf(buy(1, 500, at = nextDay), sell(1, "0.1", at = nextDay))
        accept(*held.toTypedArray())
        bar("AAA", nextDay.plusSeconds(60), "50")
        assertThat(engine.fill(nextDay.plusSeconds(600)).splitGuardSkipped).isEqualTo(2)

        assertThat(engine.expireOrders(nextDay.plusSeconds(600)).expired).isEqualTo(2)

        assertThat(held.map { row(it)["status"] }).containsOnly("EXPIRED")
        assertThat(cash(1)).isEqualTo(99_000L to 0L)
        assertThat(positions(1).single().reservedQuantity.signum()).isZero()
        assertThat(count("cash_ledger WHERE event_type = 'EXPIRE_RELEASE'")).isEqualTo(1)
        assertReconciled()
    }

    // T0의 n일 뒤. 0이 12-21 월요일
    private fun day(n: Long) = T0.plusSeconds(86_400 * n)

    private fun tradingDays() = (21..23).forEach {
        val date = LocalDate.of(2026, 12, it)
        sessions.save(MarketSession(date, Instant.parse("${date}T14:30:00Z"), Instant.parse("${date}T21:00:00Z")))
    }

    private fun holdAaaFromMonday() {
        tradingDays()
        account(1)
        accept(buy(1, 1_000))
        bar("AAA", T0.plusSeconds(60), "100")
        assertThat(engine.fill(T0.plusSeconds(600)).filled).isEqualTo(1)
    }

    private fun haltDates() =
        jdbc.queryForList("SELECT detected_date::text FROM trading_symbol_halt WHERE released_at IS NULL", String::class.java)

    @Test
    fun `주문이 없어도 보유 종목의 분할은 정지하고 다음 날 매도도 보류한다`() {
        holdAaaFromMonday()
        bar("AAA", day(1), "50")
        engine.fill(day(1).plusSeconds(600))
        assertThat(haltDates()).containsExactly("2026-12-22")

        val sold = sell(1, "0.05", at = day(2))
        accept(sold)
        bar("AAA", day(2).plusSeconds(60), "50")

        assertThat(engine.fill(day(2).plusSeconds(600)).splitGuardSkipped).isEqualTo(1)
        assertThat(row(sold)["status"]).isEqualTo("OPEN")
        assertReconciled()
    }

    @Test
    fun `분할일을 건너뛰고 따라잡아도 분할을 감지한다`() {
        holdAaaFromMonday()
        close(21, 100.0)
        close(22, 50.0)
        bar("AAA", day(1), "50")
        bar("AAA", day(2), "50")

        engine.fill(day(2).plusSeconds(600))

        assertThat(haltDates()).containsExactly("2026-12-22")
        assertReconciled()
    }

    @Test
    fun `여러 급변일을 따라잡으면 첫 급변일부터 매도를 보류한다`() {
        holdAaaFromMonday()
        val fourth = LocalDate.of(2026, 12, 24)
        sessions.save(MarketSession(fourth, day(3), day(3).plusSeconds(6 * 3600)))
        close(21, 100.0)
        close(22, 50.0)
        close(23, 50.0)
        bar("AAA", day(1), "50")
        bar("AAA", day(2).plusSeconds(60), "50")
        bar("AAA", day(3), "25")
        val sold = sell(1, "0.05", at = day(2))
        accept(sold)

        assertThat(engine.fill(day(3).plusSeconds(600)).splitGuardSkipped).isEqualTo(1)
        assertThat(haltDates()).containsExactly("2026-12-22")
        assertThat(row(sold)["status"]).isEqualTo("OPEN")
        assertReconciled()
    }

    @Test
    fun `분할 다음 날 처음 산 종목은 정지하지 않는다`() {
        tradingDays()
        account(1)
        close(18, 100.0)
        bar("AAA", T0, "50")
        close(21, 50.0)
        accept(buy(1, 1_000, at = day(1)))
        bar("AAA", day(1).plusSeconds(60), "50")
        assertThat(engine.fill(day(1).plusSeconds(600)).filled).isEqualTo(1)
        bar("AAA", day(2), "50")

        engine.fill(day(2).plusSeconds(600))

        assertThat(count("trading_symbol_halt")).isZero()
        assertReconciled()
    }

    @Test
    fun `당일 해제하면 체결하고 다시 정지하지 않으며 이후 거래일의 급변은 다시 정지한다`() {
        holdAaaFromMonday()
        val sold = sell(1, "0.05", at = day(1))
        accept(sold)
        bar("AAA", day(1).plusSeconds(60), "50")
        assertThat(engine.fill(day(1).plusSeconds(600)).splitGuardSkipped).isEqualTo(1)

        assertThat(fills.releaseHalt("AAA", day(1).plusSeconds(720))).isTrue()
        assertThat(engine.fill(day(1).plusSeconds(600)).filled).isEqualTo(1)
        assertThat(row(sold)["status"]).isEqualTo("FILLED")
        assertThat(fills.isHalted("AAA")).isFalse()

        bar("AAA", day(2), "25")
        engine.fill(day(2).plusSeconds(600))
        assertThat(haltDates()).containsExactly("2026-12-23")
        assertReconciled()
    }

    @Test
    fun `오늘 정지된 종목도 정지 전 거래일의 봉으로는 체결한다`() {
        holdAaaFromMonday()
        val sold = sell(1, "0.05", at = T0.plusSeconds(1800))
        accept(sold)
        bar("AAA", T0.plusSeconds(1860), "100")
        bar("AAA", day(1), "50")

        assertThat(engine.fill(day(1).plusSeconds(600)).filled).isEqualTo(1)

        assertThat(row(sold)["status"]).isEqualTo("FILLED")
        assertThat(haltDates()).containsExactly("2026-12-22")
        assertReconciled()
    }

    @Test
    fun `만료는 체결할 분봉이 없는 주문만 예약을 돌려놓는다`() {
        account(1)
        accept(buy(1, 1_000))
        bar("AAA", T0.plusSeconds(60), "10")
        engine.fill(later)
        // 매도의 체결 가능 시각은 AAA 분봉 뒤다
        val expiring = listOf(buy(1, 500, "ZZZ"), sell(1, "1", at = T0.plusSeconds(120)))
        val fillable = buy(1, 200, "BBB")
        bar("BBB", T0.plusSeconds(60), "1")
        val future = buy(1, 300, "ZZZ", later)
        accept(*(expiring + fillable + future).toTypedArray())

        val result = engine.expireOrders(T0.plusSeconds(600))

        assertThat(result.expired).isEqualTo(2)
        assertThat(expiring.map { row(it)["status"] }).containsOnly("EXPIRED")
        assertThat(listOf(fillable, future).map { row(it)["status"] }).containsOnly("OPEN")
        assertThat(cash(1)).isEqualTo(98_500L to 500L)
        assertThat(positions(1).single().reservedQuantity.signum()).isZero()
        assertThat(count("cash_ledger WHERE event_type = 'EXPIRE_RELEASE'")).isEqualTo(1)

        assertThat(engine.fill(T0.plusSeconds(600)).filled).isEqualTo(1)
        assertThat(row(fillable)["status"]).isEqualTo("FILLED")
        assertReconciled()
    }

    @Test
    fun `FIFO는 주문 번호가 아니라 체결 분봉과 접수 시각 순서다`() {
        account(1)
        // 한 배치는 주문 ID 순으로 저장되므로 늦게 접수한 B가 더 작은 번호를 받는다
        val a = buy(1, 1_000, id = UUID.fromString("ffffffff-ffff-ffff-ffff-ffffffffffff"))
        val b = buy(1, 2_000, at = T0.plusSeconds(600), id = UUID(0, 0))
        accept(a, b)
        assertThat(row(b)["id"] as Long).isLessThan(row(a)["id"] as Long)
        bar("AAA", T0.plusSeconds(60), "10")
        bar("AAA", T0.plusSeconds(660), "20")
        engine.fill(T0.plusSeconds(900))

        val t1 = T0.plusSeconds(1800)
        accept(sell(1, "1", at = t1))
        bar("AAA", t1.plusSeconds(60), "30")
        engine.fill(t1.plusSeconds(600))

        val lotA = jdbc.queryForMap("SELECT * FROM trade_lot WHERE order_id = ?", row(a)["id"])
        assertThat(lotA["remaining_quantity"].toString()).isEqualTo("0.000000")
        assertThat(lotA["realized_cents"]).isEqualTo(2_000L)
        assertReconciled()
    }

    @Test
    fun `인프라 오류는 다음 계좌로 넘어가지 않고 바로 던진다`() {
        account(1, 2, 3, 4)
        accept(*(1L..4L).map { buy(it, 100) }.toTypedArray())
        bar("AAA", T0.plusSeconds(60), "10")

        listOf(
            BadSqlGrammarException("test", "SELECT", SQLException("syntax", "42601")),
            DataAccessResourceFailureException("down"),
        ).forEach { failure ->
            var calls = 0
            assertThatThrownBy { engine.fill(later) { calls++; throw failure } }.isSameAs(failure)
            assertThat(calls).isEqualTo(1)
        }
        assertThat(count("trade_order WHERE status = 'OPEN'")).isEqualTo(4)
    }

    @Test
    fun `1초 넘게 잠긴 계좌만 실패 목록에 남기고 나머지는 체결한다`() {
        account(1, 2)
        accept(buy(1, 1_000), buy(2, 1_000))
        bar("AAA", T0.plusSeconds(60), "10")

        dataSource.connection.use {
            it.autoCommit = false
            it.createStatement().execute("SELECT 1 FROM trading_account WHERE account_id = 1 FOR UPDATE")
            try {
                val result = engine.fill(later)

                assertThat(result.failedAccountIds).containsExactly(1L)
                assertThat(result.filled).isEqualTo(1)
            } finally {
                it.rollback()
            }
        }
        assertReconciled()
    }

    @Test
    fun `전일 종가는 sip 자료만 본다`() {
        account(1)
        listOf("sip" to 100.0, "iex" to 1_000.0).forEach { (feed, close) ->
            stockDaily.save(
                StockDaily(
                    symbol = "AAA", sessionDate = LocalDate.of(2026, 12, 18), feed = feed, openPrice = close, highPrice = close,
                    lowPrice = close, closeRaw = close, closeAdj = close, volume = 1, tradeCount = null, vwap = null, receivedAt = T0,
                ),
            )
        }
        accept(buy(1, 1_000))
        bar("AAA", T0.plusSeconds(60), "101")

        val result = engine.fill(later)

        assertThat(result.splitGuardSkipped).isZero()
        assertThat(result.filled).isEqualTo(1)
    }
}
