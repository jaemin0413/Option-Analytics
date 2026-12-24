package com.option.domain.trading

import com.fasterxml.jackson.databind.ObjectMapper
import com.option.domain.market.entity.MarketSession
import com.option.domain.market.repository.MarketSessionRepository
import com.option.domain.market.repository.MinuteBarJdbcRepository
import com.option.domain.trading.dto.OrderView
import com.option.domain.trading.dto.PlaceOrderRequest
import com.option.domain.trading.intake.OrderIntake
import com.option.domain.trading.repository.FillJdbcRepository
import com.option.domain.trading.repository.TradingReportJdbcRepository
import com.option.domain.trading.service.TradingService
import com.option.domain.trading.service.TradingSymbolCache
import com.option.domain.trading.vo.OrderSide
import com.option.domain.trading.vo.OrderStatus
import com.option.domain.trading.vo.OrderType
import com.option.domain.trading.vo.RejectReason
import com.option.global.apiPayLoad.exception.BusinessException
import com.option.global.properties.TradingProperties
import com.option.global.security.jwt.JwtTokenProvider
import io.micrometer.core.instrument.MeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

class ImmediateFillIntegrationTest : TradingTestSupport() {
    @Autowired lateinit var orderIntake: OrderIntake
    @Autowired lateinit var sessions: MarketSessionRepository
    @Autowired lateinit var symbolCache: TradingSymbolCache
    @Autowired lateinit var reports: TradingReportJdbcRepository
    @Autowired lateinit var fills: FillJdbcRepository
    @Autowired lateinit var minuteBars: MinuteBarJdbcRepository
    @Autowired lateinit var mockMvc: MockMvc
    @Autowired lateinit var objectMapper: ObjectMapper
    @Autowired lateinit var jwt: JwtTokenProvider
    @Autowired lateinit var dataSource: DataSource
    @Autowired lateinit var meterRegistry: MeterRegistry

    private val latest = T0.minusSeconds(960)

    private fun et(dayAndTime: String): Instant = Instant.parse("2026-12-$dayAndTime-05:00")

    @BeforeEach
    fun tradingDays() {
        listOf(21, 22, 28).forEach { session(it, "16:00:00") }
        session(24, "13:00:00")
    }

    private fun session(day: Int, close: String) {
        sessions.save(MarketSession(LocalDate.of(2026, 12, day), et("${day}T09:30:00"), et("${day}T$close")))
    }

    private fun service(now: Instant = T0) = TradingService(
        repository, orderIntake, sessions, Clock.fixed(now, ZoneOffset.UTC),
        symbolCache, reports, fills, TradingProperties(), minuteBars, transactionManager,
    )

    private fun place(
        side: OrderSide = OrderSide.BUY,
        cents: Long? = null,
        quantity: String? = null,
        now: Instant = T0,
        limit: String? = null,
        id: UUID = UUID.randomUUID(),
    ): OrderView = service(now).placeOrder(
        1,
        PlaceOrderRequest(
            id, "AAA", side, cents, quantity?.let(::BigDecimal), limit?.let { OrderType.LIMIT }, limit?.let(::BigDecimal),
        ),
    ).get().order!!

    private fun cash() = repository.findAccountWithPositions(1)!!.let { it.cashAvailableCents to it.cashReservedCents }

    private fun position() = jdbc.queryForMap("SELECT quantity, reserved_quantity FROM trade_position WHERE account_id = 1")
        .let { it["quantity"].toString() to it["reserved_quantity"].toString() }

    private fun lots() = jdbc.queryForList(
        "SELECT concat_ws(',', remaining_quantity, remaining_cost_cents, realized_cents) FROM trade_lot ORDER BY acquired_at",
        String::class.java,
    )

    private fun holding() {
        account(1)
        accept(buy(1, 1_000, at = T0.minusSeconds(1800)))
        bar("AAA", T0.minusSeconds(1740), "5")
        engine.fill(T0.minusSeconds(1740))
        accept(buy(1, 1_600, at = T0.minusSeconds(1500)))
        bar("AAA", T0.minusSeconds(1440), "8")
        engine.fill(T0.minusSeconds(1440))
        bar("AAA", latest, "10")
    }

    @Test
    fun `금액 매수와 수량 매수는 여유 없이 최신 분봉 종가로 바로 체결한다`() {
        account(1)
        bar("AAA", latest, "3")
        val filled = { meterRegistry.counter("trading.fill.orders.filled").count() }
        val before = filled()

        val byAmount = place(cents = 1_000)
        val byQuantity = place(quantity = "2")

        assertThat(listOf(byAmount, byQuantity).map { it.status }).containsOnly(OrderStatus.FILLED)
        assertThat(listOf(byAmount, byQuantity).flatMap { listOf(it.fillBarAt, it.eligibleFrom) }).containsOnly(latest)
        assertThat(byAmount.fillPrice).isEqualByComparingTo("3")
        assertThat(byAmount.fillQuantity).isEqualByComparingTo("3.333333")
        assertThat(byAmount.fillCents).isEqualTo(1_000)
        assertThat(byQuantity.fillCents).isEqualTo(600)
        assertThat(byQuantity.reservedCents).isEqualTo(600)
        assertThat(byQuantity.referencePrice).isEqualByComparingTo("3")
        assertThat(cash()).isEqualTo(98_400L to 0L)
        assertThat(position()).isEqualTo("5.333333" to "0.000000")
        assertThat(filled() - before).isEqualTo(2.0)
        assertReconciled()
    }

    @ParameterizedTest
    @CsvSource(
        ", 3, 3, 3000, 100400, 1.000000, '1.000000,800,200'",
        "2500, , 2.5, 2500, 99900, 1.500000, '1.500000,1200,100'",
    )
    fun `수량 매도와 금액 매도는 FIFO로 바로 체결한다`(
        cents: Long?,
        quantity: String?,
        filled: BigDecimal,
        fillCents: Long,
        available: Long,
        held: String,
        secondLot: String,
    ) {
        holding()

        val sold = place(OrderSide.SELL, cents, quantity)

        assertThat(sold.status).isEqualTo(OrderStatus.FILLED)
        assertThat(sold.fillPrice).isEqualByComparingTo("10")
        assertThat(sold.fillQuantity).isEqualByComparingTo(filled)
        assertThat(sold.reservedQuantity).isEqualByComparingTo(filled)
        assertThat(sold.fillCents).isEqualTo(fillCents)
        assertThat(cash()).isEqualTo(available to 0L)
        assertThat(position()).isEqualTo(held to "0.000000")
        assertThat(lots()).containsExactly("0.000000,0,1000", secondLot)
        assertReconciled()
    }

    @Test
    fun `HTTP 응답은 FILLED이고 같은 주문 ID 재시도는 200이며 한 번만 체결한다`() {
        sessions.deleteAll()
        val now = Instant.now()
        sessions.save(MarketSession(LocalDate.ofInstant(now, ZoneOffset.UTC), now.minusSeconds(3600), now.plusSeconds(3600)))
        bar("AAA", now.truncatedTo(ChronoUnit.MINUTES).minusSeconds(960), "10")
        account(1)
        val id = UUID.randomUUID()
        fun send() = post("/api/trading/orders")
            .header(HttpHeaders.AUTHORIZATION, "Bearer ${jwt.createAccessToken(1)}")
            .contentType(MediaType.APPLICATION_JSON)
            .content("""{"clientOrderId":"$id","symbol":"AAA","side":"BUY","amountCents":1000}""")
            .let { mockMvc.perform(asyncDispatch(mockMvc.perform(it).andReturn())).andReturn().response }

        val created = send()
        val retried = send()

        assertThat(created.status).isEqualTo(201)
        assertThat(retried.status).isEqualTo(200)
        val data = objectMapper.readTree(created.contentAsString)["data"]
        assertThat(data["status"].asText()).isEqualTo("FILLED")
        assertThat(data["fillCents"].asLong()).isEqualTo(1_000)
        assertThat(objectMapper.readTree(retried.contentAsString)["data"]).isEqualTo(data)
        assertThat(count("trade_lot")).isEqualTo(1)
        assertThat(cash()).isEqualTo(99_000L to 0L)
        assertReconciled()
    }

    @Test
    fun `현금이나 보유가 모자라면 바로 거절한다`() {
        account(1, cash = 999)
        bar("AAA", latest, "10")

        assertThat(place(quantity = "1").rejectReason).isEqualTo(RejectReason.INSUFFICIENT_CASH)
        assertThat(place(OrderSide.SELL, quantity = "1").rejectReason).isEqualTo(RejectReason.INSUFFICIENT_POSITION)

        assertThat(cash()).isEqualTo(999L to 0L)
        assertReconciled()
    }

    @Test
    fun `같은 계좌의 먼저 접수한 대기 주문은 함께 정산하지 않는다`() {
        holding()
        val olderBuy = buy(1, 500, at = T0.minusSeconds(1200))
        val olderSell = sell(1, "1", at = T0.minusSeconds(1200))
        accept(olderBuy, olderSell)

        assertThat(place(OrderSide.SELL, quantity = "1").status).isEqualTo(OrderStatus.FILLED)

        assertThat(listOf(olderBuy, olderSell).map { repository.findOrder(1, it.clientOrderId)!!.status })
            .containsOnly(OrderStatus.OPEN)
        assertThat(position()).isEqualTo("3.000000" to "1.000000")
        assertReconciled()
    }

    @ParameterizedTest
    @CsvSource("0, FILLED", "5, FILLED", "6, OPEN")
    fun `받을 수 있는 가장 새 분봉보다 5분 넘게 오래되면 대기한다`(minutesOld: Long, status: OrderStatus) {
        account(1)
        bar("AAA", latest.minusSeconds(minutesOld * 60), "10")

        assertThat(place(cents = 1_000).status).isEqualTo(status)
        assertReconciled()
    }

    @Test
    fun `개장 직후 당일 분봉이 없으면 대기하고 개장 시각부터 체결한다`() {
        account(1)
        bar("AAA", et("18T15:59:00"), "10")

        val order = place(cents = 1_000, now = et("21T09:31:00"))

        assertThat(order.status).isEqualTo(OrderStatus.OPEN)
        assertThat(order.eligibleFrom).isEqualTo(et("21T09:30:00"))
        assertReconciled()
    }

    @Test
    fun `정지 종목과 지정가 주문은 대기한다`() {
        account(1)
        bar("AAA", latest, "10")
        assertThat(place(cents = 1_000, limit = "20").status).isEqualTo(OrderStatus.OPEN)

        jdbc.update("INSERT INTO trading_symbol_halt (symbol, reason, detected_at, detected_date) VALUES ('AAA', 'TEST', now(), '2026-12-21')")

        assertThat(place(cents = 1_000).status).isEqualTo(OrderStatus.OPEN)
        assertThatThrownBy { place(quantity = "1") }
            .isInstanceOfSatisfying(BusinessException::class.java) { assertThat(it.errorCode.code).isEqualTo("T011") }
        assertReconciled()
    }

    @Test
    fun `분할 의심이면 여유를 두고 대기하고 정지를 해제한 날까지는 바로 체결한다`() {
        account(1)
        bar("AAA", et("18T15:59:00"), "20")
        bar("AAA", latest, "10")

        val held = place(quantity = "1")
        assertThat(held.status).isEqualTo(OrderStatus.OPEN)
        assertThat(held.reservedCents).isEqualTo(1_100)

        jdbc.update(
            "INSERT INTO trading_symbol_halt (symbol, reason, detected_at, detected_date, released_at) " +
                "VALUES ('AAA', 'TEST', now(), '2026-12-21', '2026-12-21T14:50:00Z')",
        )
        assertThat(place(quantity = "1").status).isEqualTo(OrderStatus.FILLED)
        assertReconciled()
    }

    @ParameterizedTest
    @CsvSource(
        "21T15:59:00, 21T15:43:00, FILLED, 21T15:43:00",
        "21T16:00:00, 21T15:44:00, OPEN, 22T09:30:00",
        "21T16:01:00, 21T15:45:00, OPEN, 22T09:30:00",
        "24T12:59:00, 24T12:43:00, FILLED, 24T12:43:00",
        "24T13:00:00, 24T12:44:00, OPEN, 28T09:30:00",
    )
    fun `장중에만 바로 체결하고 마감부터는 다음 거래일 개장 봉을 기다린다`(now: String, barAt: String, status: OrderStatus, eligible: String) {
        account(1)
        bar("AAA", et(barAt), "10")

        val order = place(cents = 1_000, now = et(now))

        assertThat(order.status).isEqualTo(status)
        assertThat(order.eligibleFrom).isEqualTo(et(eligible))
        assertReconciled()
    }

    @Test
    fun `계좌가 잠겨 있으면 T009이고 저장하지 않는다`() {
        holding()
        dataSource.connection.use {
            it.autoCommit = false
            it.createStatement().execute("SELECT 1 FROM trading_account WHERE account_id = 1 FOR NO KEY UPDATE")
            try {
                assertThatThrownBy { place(OrderSide.SELL, quantity = "1") }
                    .isInstanceOfSatisfying(BusinessException::class.java) { e -> assertThat(e.errorCode.code).isEqualTo("T009") }
            } finally {
                it.rollback()
            }
        }
        assertThat(count("trade_order")).isEqualTo(2)
        assertThat(position()).isEqualTo("4.000000" to "0.000000")
        assertReconciled()
    }

    @Test
    fun `바로 체결하는 매도와 배치 체결이 겹쳐도 교착 없이 끝난다`() {
        account(1)
        accept(buy(1, 100_000, at = T0.minusSeconds(1800)))
        bar("AAA", T0.minusSeconds(1740), "10")
        engine.fill(T0.minusSeconds(1740))
        bar("AAA", latest, "10")
        val pool = Executors.newFixedThreadPool(2)
        try {
            repeat(20) {
                accept(sell(1, "1", at = T0.minusSeconds(1200)))
                val start = CountDownLatch(1)
                val batch = pool.submit(Callable { start.await(); engine.fill(T0) })
                val immediate = pool.submit(Callable { start.await(); place(OrderSide.SELL, quantity = "1") })
                start.countDown()
                assertThat(batch.get(10, TimeUnit.SECONDS).failedAccountIds).isEmpty()
                assertThat(immediate.get(10, TimeUnit.SECONDS).status).isEqualTo(OrderStatus.FILLED)
            }
        } finally {
            pool.shutdownNow()
        }
        assertThat(count("trade_order WHERE status = 'FILLED'")).isEqualTo(41)
        assertThat(position()).isEqualTo("60.000000" to "0.000000")
        assertReconciled()
    }

    @Test
    fun `시세의 체결 예정 시각은 바로 체결되면 그 분봉과 지금이고 아니면 대기 기준이다`() {
        account(1)
        bar("AAA", latest, "10")
        bar("AAA", latest.plusSeconds(60), "11")

        val immediate = service().getQuote("AAA")
        assertThat(immediate.delayedPrice).isEqualByComparingTo("10")
        assertThat(immediate.barAt).isEqualTo(latest)
        assertThat(immediate.estimatedFillBarAt).isEqualTo(latest)
        assertThat(immediate.estimatedConfirmAt).isEqualTo(T0)
        assertThat(place(cents = 1_000).fillPrice).isEqualByComparingTo("10")

        val closed = service(et("21T16:01:00")).getQuote("AAA")
        assertThat(closed.estimatedFillBarAt).isEqualTo(et("22T09:30:00"))
        assertThat(closed.estimatedConfirmAt).isEqualTo(et("22T09:47:00"))
    }
}
