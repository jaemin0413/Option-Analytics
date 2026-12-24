package com.option.domain.trading

import com.option.domain.market.repository.MarketSessionRepository
import com.option.domain.market.repository.MinuteBarJdbcRepository
import com.option.domain.trading.dto.OrderAcceptOutcome
import com.option.domain.trading.dto.OrderView
import com.option.domain.trading.dto.PlaceOrderRequest
import com.option.domain.trading.intake.OrderIntake
import com.option.domain.trading.repository.FillJdbcRepository
import com.option.domain.trading.repository.TradingReportJdbcRepository
import com.option.domain.trading.service.TradingService
import com.option.domain.trading.service.TradingSymbolCache
import com.option.domain.trading.vo.OrderSide
import com.option.domain.trading.vo.OrderStatus
import com.option.domain.trading.vo.RejectReason
import com.option.global.apiPayLoad.exception.BusinessException
import com.option.global.properties.TradingProperties
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.mockito.kotlin.any
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.transaction.CannotCreateTransactionException
import org.springframework.transaction.PlatformTransactionManager
import java.math.BigDecimal
import java.time.Clock
import java.time.ZoneOffset
import java.util.UUID

// 수량 매수와 금액 매도. 접수 시각은 T0, 체결 가능 시각은 T0+60초다
class TwoWayOrderIntegrationTest : TradingTestSupport() {
    @Autowired lateinit var orderIntake: OrderIntake
    @Autowired lateinit var sessions: MarketSessionRepository
    @Autowired lateinit var symbolCache: TradingSymbolCache
    @Autowired lateinit var reports: TradingReportJdbcRepository
    @Autowired lateinit var fills: FillJdbcRepository
    @Autowired lateinit var minuteBars: MinuteBarJdbcRepository

    private val later = T0.plusSeconds(3600)

    private fun service(transactions: PlatformTransactionManager = transactionManager) = TradingService(
        repository, orderIntake, sessions, Clock.fixed(T0, ZoneOffset.UTC),
        symbolCache, reports, fills, TradingProperties(), minuteBars, transactions,
    )

    private fun place(side: OrderSide, cents: Long? = null, quantity: String? = null, id: UUID = UUID.randomUUID()): OrderAcceptOutcome =
        service().placeOrder(1, PlaceOrderRequest(id, "AAA", side, cents, quantity?.let(::BigDecimal))).get()

    private fun buyQuantity(quantity: String, id: UUID = UUID.randomUUID()) = place(OrderSide.BUY, quantity = quantity, id = id).order!!

    private fun sellAmount(cents: Long, id: UUID = UUID.randomUUID()) = place(OrderSide.SELL, cents, id = id).order!!

    private fun order(order: OrderView) = repository.findOrder(1, order.clientOrderId)!!

    private fun cash() = repository.findAccountWithPositions(1)!!.let { it.cashAvailableCents to it.cashReservedCents }

    // 보유 수량과 예약 수량
    private fun position() = jdbc.queryForMap("SELECT quantity, reserved_quantity FROM trade_position WHERE account_id = 1")
        .let { it["quantity"].toString() to it["reserved_quantity"].toString() }

    // 최신가 10달러
    private fun quoted(cash: Long = 100_000) {
        account(1, cash = cash)
        bar("AAA", T0.minusSeconds(60), "10")
    }

    // 10주를 100달러에 사 둔다. 남은 현금 90,000, 최신가 10달러
    private fun holding() {
        account(1)
        accept(buy(1, 10_000, at = T0.minusSeconds(600)))
        bar("AAA", T0.minusSeconds(480), "10")
        engine.fill(T0)
    }

    private fun fillAt(open: String) {
        bar("AAA", T0.plusSeconds(60), open)
        engine.fill(later)
        assertReconciled()
    }

    private fun assertCode(code: String, work: () -> Unit) {
        assertThatThrownBy { work() }.isInstanceOfSatisfying(BusinessException::class.java) { assertThat(it.errorCode.code).isEqualTo(code) }
    }

    // 2주 * 10달러 * 1.1 = 2200센트
    @ParameterizedTest
    @CsvSource(
        "9, FILLED, , 1800, 98200",
        "11, FILLED, , 2200, 97800",
        "11.01, REJECTED, PRICE_BUFFER_EXCEEDED, , 100000",
    )
    fun `수량 매수는 예약 안이면 남은 돈을 돌려주고 넘으면 거절한다`(
        open: String,
        status: OrderStatus,
        reason: RejectReason?,
        fillCents: Long?,
        available: Long,
    ) {
        quoted()
        val placed = buyQuantity("2")
        assertThat(placed.status).isEqualTo(OrderStatus.OPEN)
        assertThat(placed.reservedCents).isEqualTo(2_200)
        assertThat(placed.referencePrice).isEqualByComparingTo("10")
        assertThat(placed.amountCents).isNull()
        assertThat(cash()).isEqualTo(97_800L to 2_200L)
        assertReconciled()

        fillAt(open)

        val closed = order(placed)
        assertThat(closed.status).isEqualTo(status)
        assertThat(closed.rejectReason).isEqualTo(reason)
        assertThat(closed.fillCents).isEqualTo(fillCents)
        assertThat(cash()).isEqualTo(available to 0L)
        assertThat(count("trade_lot")).isEqualTo(if (status == OrderStatus.FILLED) 1L else 0L)
    }

    // 9달러 / (10달러 * 0.9) = 1주 예약
    @ParameterizedTest
    @CsvSource(
        "12, FILLED, , 900, 9.250000, 90900",
        "9, FILLED, , 900, 9.000000, 90900",
        "8.99, REJECTED, PRICE_BUFFER_EXCEEDED, , 10.000000, 90000",
    )
    fun `금액 매도는 예약 안이면 남은 수량을 풀고 넘으면 거절한다`(
        open: String,
        status: OrderStatus,
        reason: RejectReason?,
        fillCents: Long?,
        held: String,
        available: Long,
    ) {
        holding()
        val placed = sellAmount(900)
        assertThat(placed.status).isEqualTo(OrderStatus.OPEN)
        assertThat(placed.reservedQuantity).isEqualByComparingTo("1")
        assertThat(placed.quantity).isNull()
        assertThat(position()).isEqualTo("10.000000" to "1.000000")
        assertReconciled()

        fillAt(open)

        val closed = order(placed)
        assertThat(closed.status).isEqualTo(status)
        assertThat(closed.rejectReason).isEqualTo(reason)
        assertThat(closed.fillCents).isEqualTo(fillCents)
        assertThat(position()).isEqualTo(held to "0.000000")
        assertThat(cash()).isEqualTo(available to 0L)
        assertThat(count("cash_ledger WHERE order_id = ${placed.id}")).isEqualTo(if (status == OrderStatus.FILLED) 1L else 0L)
    }

    @Test
    fun `예약은 올림하고 금액 매도의 체결 수량은 내림한다`() {
        holding()
        // 1100.0011센트
        val buy = buyQuantity("1.000001")
        // 1.0011111...주
        val sell = sellAmount(901)
        assertThat(buy.reservedCents).isEqualTo(1_101)
        assertThat(sell.reservedQuantity).isEqualByComparingTo("1.001112")

        fillAt("11")

        assertThat(order(buy).fillCents).isEqualTo(1_100)
        // 0.8190909...주
        assertThat(order(sell).fillQuantity).isEqualByComparingTo("0.819090")
        assertThat(order(sell).fillCents).isEqualTo(900)
        assertThat(position()).isEqualTo("10.180911" to "0.000000")
        assertThat(cash()).isEqualTo(89_800L to 0L)
    }

    @Test
    fun `수량 매수의 체결 금액이 0센트면 예약을 모두 푼다`() {
        account(1)
        bar("AAA", T0.minusSeconds(60), "1000000")
        val placed = buyQuantity("0.000001")
        assertThat(placed.reservedCents).isEqualTo(110)

        fillAt("1")

        assertThat(order(placed).rejectReason).isEqualTo(RejectReason.ZERO_FILL)
        assertThat(cash()).isEqualTo(100_000L to 0L)
    }

    @Test
    fun `금액 매도의 체결 수량이 0이면 예약을 모두 푼다`() {
        holding()
        val placed = sellAmount(100)

        fillAt("200000000")

        assertThat(order(placed).rejectReason).isEqualTo(RejectReason.ZERO_FILL)
        assertThat(position()).isEqualTo("10.000000" to "0.000000")
    }

    @Test
    fun `새 주문도 취소하면 예약을 모두 푼다`() {
        holding()
        val buy = buyQuantity("2")
        val sell = sellAmount(900)

        listOf(buy, sell).forEach { service().cancelOrder(1, it.clientOrderId) }

        assertThat(cash()).isEqualTo(90_000L to 0L)
        assertThat(position()).isEqualTo("10.000000" to "0.000000")
        assertReconciled()
    }

    @Test
    fun `새 주문도 만료하면 예약을 모두 푼다`() {
        holding()
        val buy = buyQuantity("2")
        val sell = sellAmount(900)

        assertThat(engine.expireOrders(later).expired).isEqualTo(2)

        assertThat(listOf(buy, sell).map { order(it).status }).containsOnly(OrderStatus.EXPIRED)
        assertThat(cash()).isEqualTo(90_000L to 0L)
        assertThat(position()).isEqualTo("10.000000" to "0.000000")
        assertReconciled()
    }

    @Test
    fun `잔액이나 보유가 예약에 못 미치면 거절로 저장한다`() {
        quoted(cash = 2_199)
        val buy = buyQuantity("2")
        val sell = sellAmount(900)

        assertThat(buy.rejectReason).isEqualTo(RejectReason.INSUFFICIENT_CASH)
        assertThat(sell.rejectReason).isEqualTo(RejectReason.INSUFFICIENT_POSITION)
        assertThat(cash()).isEqualTo(2_199L to 0L)
        assertReconciled()
    }

    @Test
    fun `시세가 없거나 정지된 종목은 새 주문을 받지 않는다`() {
        account(1)
        assertCode("T010") { buyQuantity("1") }
        assertCode("T010") { sellAmount(900) }
        bar("AAA", T0.minusSeconds(60), "10")
        halt()
        assertCode("T011") { buyQuantity("1") }
        assertCode("T011") { sellAmount(900) }
        assertThat(count("trade_order")).isZero()
        // 기존 주문 방식은 시세를 보지 않는다
        assertThat(place(OrderSide.BUY, 100).order!!.status).isEqualTo(OrderStatus.OPEN)
        assertReconciled()
    }

    @Test
    fun `접수한 주문의 재시도는 정지되거나 시세가 바뀌어도 원래 주문을 돌려준다`() {
        holding()
        val buyId = UUID.randomUUID()
        val sellId = UUID.randomUUID()
        val buy = buyQuantity("0.1", buyId)
        val sell = sellAmount(900, sellId)
        fun assertReplayed() {
            assertThat(place(OrderSide.BUY, quantity = "0.1", id = buyId))
                .isEqualTo(OrderAcceptOutcome(OrderAcceptOutcome.Result.DUPLICATE, order(buy)))
            assertThat(place(OrderSide.SELL, 900, id = sellId))
                .isEqualTo(OrderAcceptOutcome(OrderAcceptOutcome.Result.DUPLICATE, order(sell)))
            assertThat(place(OrderSide.BUY, quantity = "0.2", id = buyId).result).isEqualTo(OrderAcceptOutcome.Result.CONFLICT)
        }

        // 최신가가 바뀌어 예약이 1달러에 못 미친다
        bar("AAA", T0.minusSeconds(30), "1")
        assertReplayed()
        halt()
        assertReplayed()
        jdbc.execute("DELETE FROM trading_symbol_halt")
        jdbc.execute("DELETE FROM minute_bar")
        assertReplayed()

        assertThat(order(buy).reservedCents).isEqualTo(110)
        assertThat(count("trade_order")).isEqualTo(3)
        assertReconciled()
    }

    @Test
    fun `시세를 읽을 커넥션을 못 얻으면 기존 주문을 다시 조회하지 않고 바로 503으로 알린다`() {
        quoted()
        val id = UUID.randomUUID()
        buyQuantity("1", id)
        val exhausted = mock<PlatformTransactionManager> {
            on { getTransaction(any()) } doThrow CannotCreateTransactionException("커넥션 없음")
        }

        // 다시 조회하면 DUPLICATE가 돌아온다
        assertCode("T009") {
            service(exhausted).placeOrder(1, PlaceOrderRequest(id, "AAA", OrderSide.BUY, quantity = BigDecimal("1")))
        }
    }

    @Test
    fun `예약이 1달러 미만이거나 범위를 넘으면 400으로 거절한다`() {
        quoted()

        // 0.09주 * 11달러 = 99센트
        assertCode("T005") { buyQuantity("0.09") }
        bar("AAA", T0.minusSeconds(30), "900000")
        assertCode("T005") { buyQuantity("999999999999.999999") }
        bar("AAA", T0.minusSeconds(20), "0.01")
        assertCode("T005") { sellAmount(Long.MAX_VALUE) }
        assertThat(count("trade_order")).isZero()

        // 범위 안의 큰 값은 잔액 부족으로 끝난다
        assertThat(buyQuantity("999999999999.999999").rejectReason).isEqualTo(RejectReason.INSUFFICIENT_CASH)
        assertReconciled()
    }

    @Test
    fun `같은 종목의 기존 주문과 새 주문을 한 번에 정산한다`() {
        holding()
        val sellQuantity = place(OrderSide.SELL, quantity = "7").order!!
        val sold = sellAmount(900)
        val bought = buyQuantity("1")
        val amountBuy = place(OrderSide.BUY, 500).order!!
        // 최신가를 올려 1주만 예약한 뒤 10달러에 체결하면 1.8주가 필요하다
        bar("AAA", T0.minusSeconds(30), "20")
        val overSell = sellAmount(1_800)
        // 최신가를 내려 550센트만 예약한 뒤 10달러에 체결하면 1000센트가 필요하다
        bar("AAA", T0.minusSeconds(20), "5")
        val overBuy = buyQuantity("1")
        assertThat(position()).isEqualTo("10.000000" to "9.000000")
        assertReconciled()

        fillAt("10")

        assertThat(listOf(sellQuantity, sold, bought, amountBuy).map { order(it).status }).containsOnly(OrderStatus.FILLED)
        assertThat(listOf(overSell, overBuy).map { order(it).rejectReason }).containsOnly(RejectReason.PRICE_BUFFER_EXCEEDED)
        // 10 - 7 - 0.9 + 1 + 0.5
        assertThat(position()).isEqualTo("3.600000" to "0.000000")
        // 90,000 + 7,000 + 900 - 1,000 - 500
        assertThat(cash()).isEqualTo(96_400L to 0L)
    }

    @Test
    fun `보유 전량을 예약한 매도가 함께 체결돼도 예약은 보유를 넘지 않는다`() {
        holding()
        place(OrderSide.SELL, quantity = "9")
        sellAmount(900)
        assertThat(position()).isEqualTo("10.000000" to "10.000000")

        fillAt("12")

        assertThat(position()).isEqualTo("0.250000" to "0.000000")
    }

    private fun halt() {
        jdbc.update(
            "INSERT INTO trading_symbol_halt (symbol, reason, detected_at, detected_date) " +
                "VALUES ('AAA', 'SPLIT_SUSPECTED', now(), '2026-12-21')",
        )
    }
}
