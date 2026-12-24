package com.option.domain.trading

import com.fasterxml.jackson.databind.ObjectMapper
import com.option.domain.market.entity.MarketSession
import com.option.domain.market.repository.MarketSessionRepository
import com.option.domain.market.repository.MinuteBarJdbcRepository
import com.option.domain.trading.dto.OrderAcceptOutcome
import com.option.domain.trading.dto.OrderView
import com.option.domain.trading.dto.PlaceOrderRequest
import com.option.domain.trading.dto.RequestHasher
import com.option.domain.trading.intake.OrderIntake
import com.option.domain.trading.repository.FillJdbcRepository
import com.option.domain.trading.repository.SymbolHalt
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
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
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
import java.util.UUID

class LimitOrderIntegrationTest : TradingTestSupport() {
    @Autowired lateinit var orderIntake: OrderIntake
    @Autowired lateinit var sessions: MarketSessionRepository
    @Autowired lateinit var symbolCache: TradingSymbolCache
    @Autowired lateinit var reports: TradingReportJdbcRepository
    @Autowired lateinit var fills: FillJdbcRepository
    @Autowired lateinit var minuteBars: MinuteBarJdbcRepository
    @Autowired lateinit var mockMvc: MockMvc
    @Autowired lateinit var objectMapper: ObjectMapper
    @Autowired lateinit var jwt: JwtTokenProvider

    private val later = T0.plusSeconds(3600)

    private fun service(now: Instant = T0) = TradingService(
        repository, orderIntake, sessions, Clock.fixed(now, ZoneOffset.UTC),
        symbolCache, reports, fills, TradingProperties(), minuteBars, transactionManager,
    )

    private fun place(side: OrderSide, limit: String, cents: Long? = null, quantity: String? = null, id: UUID = UUID.randomUUID()) =
        service().placeOrder(
            1,
            PlaceOrderRequest(id, "AAA", side, cents, quantity?.let(::BigDecimal), OrderType.LIMIT, BigDecimal(limit)),
        ).get()

    private fun order(order: OrderView) = repository.findOrder(1, order.clientOrderId)!!

    private fun cash() = repository.findAccountWithPositions(1)!!.let { it.cashAvailableCents to it.cashReservedCents }

    private fun position() = jdbc.queryForMap("SELECT quantity, reserved_quantity FROM trade_position WHERE account_id = 1")
        .let { it["quantity"].toString() to it["reserved_quantity"].toString() }

    private fun holding() {
        account(1)
        accept(buy(1, 10_000, at = T0.minusSeconds(1800)))
        bar("AAA", T0.minusSeconds(1680), "10")
        engine.fill(T0.minusSeconds(1200))
    }

    private fun assertCode(code: String, work: () -> Unit) {
        assertThatThrownBy { work() }.isInstanceOfSatisfying(BusinessException::class.java) { assertThat(it.errorCode.code).isEqualTo(code) }
    }

    @ParameterizedTest
    @CsvSource(
        "BUY, , 2, 9, 10, 10, 8.5, 9, 2, 1800",
        "BUY, , 2, 9, 8, 8, 8, 8, 2, 1600",
        "BUY, 1800, , 9, 10, 10, 9, 9, 2, 1800",
        "BUY, 1000, , 9, 7, 7, 7, 7, 1.428571, 1000",
        "BUY, 100, , 8000, 7000, 7000, 7000, 7000, 0.000142, 99",
        "SELL, , 2, 11, 10, 11.5, 10, 11, 2, 2200",
        "SELL, , 2, 11, 12, 12, 12, 12, 2, 2400",
        "SELL, 2200, , 11, 10, 11, 10, 11, 2, 2200",
        "SELL, 2200, , 11, 12.5, 12.5, 12.5, 12.5, 1.76, 2200",
    )
    fun `지정가에 닿은 봉에서 지정가나 더 유리한 시가로 전량 체결한다`(
        side: OrderSide,
        cents: Long?,
        quantity: String?,
        limit: String,
        open: String,
        high: String,
        low: String,
        price: BigDecimal,
        filled: BigDecimal,
        fillCents: Long,
    ) {
        holding()
        val placed = place(side, limit, cents, quantity).order!!
        assertThat(placed.status).isEqualTo(OrderStatus.OPEN)
        assertThat(placed.referencePrice).isNull()
        assertReconciled()

        bar("AAA", T0, open, high, low)
        assertThat(engine.fill(later).filled).isEqualTo(1)

        val closed = order(placed)
        assertThat(closed.fillPrice).isEqualByComparingTo(price)
        assertThat(closed.fillQuantity).isEqualByComparingTo(filled)
        assertThat(closed.fillCents).isEqualTo(fillCents)
        assertThat(cash()).isEqualTo(90_000 + (if (side == OrderSide.BUY) -fillCents else fillCents) to 0L)
        val held = if (side == OrderSide.BUY) BigDecimal.TEN + filled else BigDecimal.TEN - filled
        assertThat(position()).isEqualTo(held.setScale(6).toPlainString() to "0.000000")
        assertReconciled()
    }

    @Test
    fun `예약은 여유 없이 요청값이나 지정가로 계산한다`() {
        holding()
        assertThat(place(OrderSide.BUY, "9", quantity = "2").order!!.reservedCents).isEqualTo(1_800)
        assertThat(place(OrderSide.BUY, "9", cents = 500).order!!.reservedCents).isEqualTo(500)
        assertThat(place(OrderSide.SELL, "11", quantity = "2").order!!.reservedQuantity).isEqualByComparingTo("2")
        assertThat(place(OrderSide.SELL, "11", cents = 900).order!!.reservedQuantity).isEqualByComparingTo("0.818182")
        assertThat(cash()).isEqualTo(87_700L to 2_300L)
        assertReconciled()
    }

    @Test
    fun `1센트 미만이 남는 수량 매수는 올려 예약하고 체결에서 거절되지 않는다`() {
        account(1)
        val placed = place(OrderSide.BUY, "9.999999", quantity = "1.000001").order!!
        assertThat(placed.reservedCents).isEqualTo(1_001)

        bar("AAA", T0, "20", "20", "9.999999")
        engine.fill(later)

        assertThat(order(placed).status).isEqualTo(OrderStatus.FILLED)
        assertThat(order(placed).fillCents).isEqualTo(1_000)
        assertThat(cash()).isEqualTo(99_000L to 0L)
        assertReconciled()
    }

    @Test
    fun `체결 가능 시각 전의 봉과 닿지 않은 봉은 지나가고 뒤의 봉에서 체결한다`() {
        holding()
        val bought = place(OrderSide.BUY, "9", quantity = "1").order!!
        val sold = place(OrderSide.SELL, "11", quantity = "1").order!!
        bar("AAA", T0.minusSeconds(960), "10", "20", "1")
        bar("AAA", T0, "10", "10.999999", "9.000001")
        assertThat(engine.fill(T0).filled).isZero()
        bar("AAA", T0.plusSeconds(60), "10", "11", "9")

        assertThat(engine.fill(later).filled).isEqualTo(2)

        assertThat(listOf(bought, sold).map { order(it).fillBarAt }).containsOnly(T0.plusSeconds(60))
        assertThat(order(bought).fillPrice).isEqualByComparingTo("9")
        assertThat(order(sold).fillPrice).isEqualByComparingTo("11")
        assertReconciled()
    }

    @Test
    fun `분봉이 있어도 지정가에 닿지 않으면 만료하고 예약을 모두 돌려놓는다`() {
        holding()
        val orders = listOf(
            place(OrderSide.BUY, "9", quantity = "1").order!!,
            place(OrderSide.BUY, "9", cents = 500).order!!,
            place(OrderSide.SELL, "11", quantity = "1").order!!,
            place(OrderSide.SELL, "11", cents = 900).order!!,
        )
        bar("AAA", T0, "10", "10.999999", "9.000001")
        assertThat(engine.fill(later).filled).isZero()

        assertThat(engine.expireOrders(later).expired).isEqualTo(4)

        assertThat(orders.map { order(it).status }).containsOnly(OrderStatus.EXPIRED)
        assertThat(cash()).isEqualTo(90_000L to 0L)
        assertThat(position()).isEqualTo("10.000000" to "0.000000")
        assertReconciled()
    }

    @Test
    fun `지정가에 닿은 봉이 있는 주문은 만료하지 않는다`() {
        holding()
        val orders = listOf(
            place(OrderSide.BUY, "9", quantity = "1").order!!,
            place(OrderSide.SELL, "11", quantity = "1").order!!,
        )
        bar("AAA", T0, "10", "11", "9")

        assertThat(engine.expireOrders(later).expired).isZero()

        assertThat(orders.map { order(it).status }).containsOnly(OrderStatus.OPEN)
        assertThat(engine.fill(later).filled).isEqualTo(2)
        assertReconciled()
    }

    @Test
    fun `분할 판정은 지정가가 아니라 당일 첫 봉의 시가로 한다`() {
        account(1)
        bar("AAA", T0.minusSeconds(86_400), "100")
        bar("AAA", T0.minusSeconds(1200), "100")
        val placed = place(OrderSide.BUY, "60", quantity = "1").order!!
        bar("AAA", T0, "100", "100", "59")

        val result = engine.fill(later)

        assertThat(result.splitGuardSkipped).isZero()
        assertThat(order(placed).fillPrice).isEqualByComparingTo("60")
        assertReconciled()
    }

    @Test
    fun `지정가는 시간이 지나도 취소할 수 있고 예약을 돌려놓는다`() {
        holding()
        val orders = listOf(
            place(OrderSide.BUY, "9", quantity = "1").order!!,
            place(OrderSide.SELL, "11", quantity = "1").order!!,
        )
        bar("AAA", orders.first().eligibleFrom, "10", "10.99", "9.01")

        orders.forEach { service(T0.plusSeconds(86_400 * 3)).cancelOrder(1, it.clientOrderId) }

        assertThat(orders.map { order(it).status }).containsOnly(OrderStatus.CANCELLED)
        assertThat(cash()).isEqualTo(90_000L to 0L)
        assertThat(position()).isEqualTo("10.000000" to "0.000000")
        assertReconciled()
    }

    @Test
    fun `지정가에 닿은 분봉이 공개되면 정산 전에 취소할 수 없다`() {
        holding()
        val orders = listOf(
            place(OrderSide.BUY, "9", quantity = "1").order!!,
            place(OrderSide.SELL, "11", quantity = "1").order!!,
        )
        val barAt = orders.first().eligibleFrom
        bar("AAA", barAt, "10", "11", "9")
        val atVisibility = service(barAt.plusSeconds(16 * 60))
        assertThat(atVisibility.getMinuteBars("AAA", 1).bars.map { it.barAt }).contains(barAt)

        orders.forEach {
            assertCode("T007") { atVisibility.cancelOrder(1, it.clientOrderId) }
            assertThat(order(it).status).isEqualTo(OrderStatus.OPEN)
        }
        assertThat(cash()).isEqualTo(89_100L to 900L)
        assertThat(position()).isEqualTo("10.000000" to "1.000000")
        assertThat(engine.fill(barAt).filled).isEqualTo(2)
        assertReconciled()
    }

    @Test
    fun `유효 거래일 밖의 봉과 거래 정지 중인 봉은 지정가 취소를 막지 않는다`() {
        account(1)
        val day = LocalDate.parse("2026-12-21")
        val close = T0.plusSeconds(6 * 3600)
        sessions.save(MarketSession(day, T0.minusSeconds(1800), close))
        val outside = place(OrderSide.BUY, "9", quantity = "1").order!!
        bar("AAA", outside.eligibleFrom.minusSeconds(60), "8")
        bar("AAA", T0.plusSeconds(86_400), "8")
        assertThat(service(T0.plusSeconds(90_000)).cancelOrder(1, outside.clientOrderId).status).isEqualTo(OrderStatus.CANCELLED)

        val halted = place(OrderSide.BUY, "9", quantity = "1").order!!
        bar("AAA", halted.eligibleFrom, "8")
        fills.recordHalts(listOf(SymbolHalt("AAA", "SPLIT_SUSPECTED", T0, day, BigDecimal.TEN, BigDecimal("8"))))
        assertThat(service(T0.plusSeconds(60)).cancelOrder(1, halted.clientOrderId).status).isEqualTo(OrderStatus.CANCELLED)
        assertReconciled()
    }

    @Test
    fun `잔액이나 보유가 모자라면 거절로 저장한다`() {
        account(1, cash = 999)

        assertThat(place(OrderSide.BUY, "5", quantity = "2").order!!.rejectReason).isEqualTo(RejectReason.INSUFFICIENT_CASH)
        assertThat(place(OrderSide.SELL, "5", quantity = "1").order!!.rejectReason).isEqualTo(RejectReason.INSUFFICIENT_POSITION)

        assertThat(cash()).isEqualTo(999L to 0L)
        assertReconciled()
    }

    @Test
    fun `지정가와 주문 유형이 맞지 않거나 예약이 범위 밖이면 400이다`() {
        account(1)
        val limit = BigDecimal.TEN
        listOf(
            PlaceOrderRequest(UUID.randomUUID(), "AAA", OrderSide.BUY, 100, orderType = OrderType.LIMIT),
            PlaceOrderRequest(UUID.randomUUID(), "AAA", OrderSide.BUY, 100, orderType = OrderType.MARKET, limitPrice = limit),
            PlaceOrderRequest(UUID.randomUUID(), "AAA", OrderSide.BUY, 100, limitPrice = limit),
        ).forEach { assertCode("T005") { service().placeOrder(1, it) } }
        assertCode("T005") { place(OrderSide.BUY, "11", quantity = "0.09") }
        assertCode("T005") { place(OrderSide.BUY, "999999999999", quantity = "999999999999") }
        assertCode("T005") { place(OrderSide.SELL, "0.000001", cents = Long.MAX_VALUE) }
        assertThat(count("trade_order")).isZero()
    }

    @Test
    fun `재시도는 원래 주문을 돌려주고 지정가만 달라도 충돌이다`() {
        account(1)
        val id = UUID.randomUUID()
        val first = place(OrderSide.BUY, "9", quantity = "1", id = id).order!!

        assertThat(place(OrderSide.BUY, "9.000", quantity = "1", id = id))
            .isEqualTo(OrderAcceptOutcome(OrderAcceptOutcome.Result.DUPLICATE, order(first)))
        assertThat(place(OrderSide.BUY, "8", quantity = "1", id = id).result).isEqualTo(OrderAcceptOutcome.Result.CONFLICT)
        assertThat(count("trade_order")).isEqualTo(1)
        assertReconciled()
    }

    @Test
    fun `시장가의 요청 해시는 바뀌지 않는다`() {
        assertThat(RequestHasher.hash(1, "AAA", OrderSide.BUY, 1_000, null))
            .isEqualTo("94fa60187d6a3611ca162ef08afc869d635f4fcc0a7361886281ce4740bcac42")
        assertThat(RequestHasher.hash(1, "aaa", OrderSide.SELL, null, BigDecimal("1.500000")))
            .isEqualTo("ff8979a0a62862b5dd9ee2cd48dede4aebc0de3dc094f25cb0edff5abfe27feb")
    }

    @Test
    fun `HTTP는 주문 유형과 지정가를 받고 돌려주며 잘못된 값은 400이다`() {
        account(1)
        fun send(extra: String) = post("/api/trading/orders")
            .header(HttpHeaders.AUTHORIZATION, "Bearer ${jwt.createAccessToken(1)}")
            .contentType(MediaType.APPLICATION_JSON)
            .content("""{"clientOrderId":"${UUID.randomUUID()}","symbol":"AAA","side":"BUY","amountCents":100$extra}""")
            .let { request ->
                val first = mockMvc.perform(request).andReturn()
                if (first.request.isAsyncStarted) mockMvc.perform(asyncDispatch(first)).andReturn().response else first.response
            }

        listOf(
            ""","orderType":"STOP"""",
            ""","orderType":1""",
            ""","orderType":"1"""",
            ""","orderType":"LIMIT","limitPrice":0""",
            ""","orderType":"LIMIT","limitPrice":-1""",
            ""","orderType":"LIMIT","limitPrice":1.0000001""",
            ""","orderType":"LIMIT","limitPrice":1e2147483647""",
        ).forEach { assertThat(send(it).status).`as`(it).isEqualTo(400) }
        assertThat(count("trade_order")).isZero()

        fun data(extra: String) = send(extra).also { assertThat(it.status).`as`(extra).isEqualTo(201) }
            .let { objectMapper.readTree(it.contentAsString)["data"] }
        listOf("", ""","orderType":null""").forEach {
            assertThat(data(it)["orderType"].asText()).isEqualTo("MARKET")
        }
        val limit = data(""","orderType":"LIMIT","limitPrice":12.5""")
        assertThat(limit["orderType"].asText()).isEqualTo("LIMIT")
        assertThat(limit["limitPrice"].asDouble()).isEqualTo(12.5)
        assertReconciled()
    }
}
