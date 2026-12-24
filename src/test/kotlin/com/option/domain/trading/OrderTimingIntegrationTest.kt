package com.option.domain.trading

import com.option.domain.market.entity.MarketSession
import com.option.domain.market.repository.MarketSessionRepository
import com.option.domain.market.repository.MinuteBarJdbcRepository
import com.option.domain.trading.dto.PlaceOrderRequest
import com.option.domain.trading.intake.OrderIntake
import com.option.domain.trading.repository.FillJdbcRepository
import com.option.domain.trading.repository.TradingReportJdbcRepository
import com.option.domain.trading.service.TradingService
import com.option.domain.trading.service.TradingSymbolCache
import com.option.domain.trading.vo.OrderSide
import com.option.domain.trading.vo.OrderStatus
import com.option.global.apiPayLoad.exception.BusinessException
import com.option.global.properties.TradingProperties
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.beans.factory.annotation.Autowired
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

class OrderTimingIntegrationTest : TradingTestSupport() {
    @Autowired lateinit var orderIntake: OrderIntake
    @Autowired lateinit var sessions: MarketSessionRepository
    @Autowired lateinit var symbolCache: TradingSymbolCache
    @Autowired lateinit var reports: TradingReportJdbcRepository
    @Autowired lateinit var fills: FillJdbcRepository
    @Autowired lateinit var minuteBars: MinuteBarJdbcRepository

    private fun et(dayAndTime: String): Instant = Instant.parse("2026-12-$dayAndTime-05:00")

    private fun service(now: Instant) = TradingService(
        repository, orderIntake, sessions, Clock.fixed(now, ZoneOffset.UTC),
        symbolCache, reports, fills, TradingProperties(), minuteBars, transactionManager,
    )

    @ParameterizedTest
    @CsvSource(
        "21T10:30:20, 21T10:15:00, 21T10:31:00",
        "21T09:31:10, 21T09:30:00, 21T09:46:00",
        "21T15:59:30, 21T15:44:00, 21T16:00:00",
        "21T16:00:00, 22T09:30:00, 22T09:46:00",
        "21T16:01:00, 22T09:30:00, 22T09:46:00",
        "21T16:05:30, 22T09:30:00, 22T09:46:00",
        "21T20:00:10, 22T09:30:00, 22T09:46:00",
        "22T08:00:00, 22T09:30:00, 22T09:46:00",
        "19T12:00:00, 21T09:30:00, 21T09:46:00",
    )
    fun `체결 가능 시각은 지연 시계의 다음 1분이고 시장가 취소는 그 봉이 보이기 전까지다`(accepted: String, eligible: String, deadline: String) {
        listOf(21, 22).forEach {
            sessions.save(MarketSession(LocalDate.of(2026, 12, it), et("${it}T09:30:00"), et("${it}T16:00:00")))
        }
        account(1)
        fun place() = service(et(accepted))
            .placeOrder(1, PlaceOrderRequest(UUID.randomUUID(), "AAA", OrderSide.BUY, 100)).get().order!!
        val inTime = place()
        val late = place()

        assertThat(inTime.eligibleFrom).isEqualTo(et(eligible))
        assertThat(service(et(deadline).minusSeconds(1)).cancelOrder(1, inTime.clientOrderId).status)
            .isEqualTo(OrderStatus.CANCELLED)
        assertThatThrownBy { service(et(deadline)).cancelOrder(1, late.clientOrderId) }
            .isInstanceOfSatisfying(BusinessException::class.java) { assertThat(it.errorCode.code).isEqualTo("T007") }
        assertReconciled()
    }
}
