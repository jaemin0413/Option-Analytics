package com.option.domain.trading.dto

import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.core.JsonToken
import com.fasterxml.jackson.databind.DeserializationContext
import com.fasterxml.jackson.databind.annotation.JsonDeserialize
import com.fasterxml.jackson.databind.deser.std.StdDeserializer
import com.option.domain.model.calculator.ta.Grade
import com.option.domain.trading.repository.LatestBar
import com.option.domain.trading.vo.OrderSide
import com.option.domain.trading.vo.OrderStatus
import com.option.domain.trading.vo.OrderType
import com.option.domain.trading.vo.RejectReason
import com.option.domain.trading.vo.SignalType
import jakarta.validation.constraints.DecimalMax
import jakarta.validation.constraints.Digits
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Positive
import java.math.BigDecimal
import java.security.MessageDigest
import java.time.Instant
import java.util.HexFormat
import java.util.UUID

// 기본 변환은 100.99를 100으로 자르고 "100"도 받는다. 금액은 JSON 정수만 받는다
class IntegerOnlyDeserializer : StdDeserializer<Long>(Long::class.java) {
    override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Long =
        if (p.hasToken(JsonToken.VALUE_NUMBER_INT)) p.longValue else ctxt.handleUnexpectedToken(Long::class.java, p) as Long
}

const val SYMBOL_PATTERN = "[A-Za-z0-9.\\-]{1,16}"

data class CreateAccountRequest(
    // 1달러에서 1,000만 달러
    @field:Min(100) @field:Max(1_000_000_000)
    @JsonDeserialize(using = IntegerOnlyDeserializer::class)
    val initialCashCents: Long,
)

data class PlaceOrderRequest(
    val clientOrderId: UUID,
    @field:Pattern(regexp = SYMBOL_PATTERN)
    val symbol: String,
    val side: OrderSide,
    @field:Min(100)
    @JsonDeserialize(using = IntegerOnlyDeserializer::class)
    val amountCents: Long? = null,
    // NUMERIC(18,6)에 들어가는 범위
    // @Digits는 1e2147483647을 통과시키므로 상한을 따로 둔다
    @field:Positive @field:Digits(integer = 12, fraction = 6) @field:DecimalMax("999999999999.999999")
    val quantity: BigDecimal? = null,
    val orderType: OrderType? = null,
    @field:Positive @field:Digits(integer = 12, fraction = 6) @field:DecimalMax("999999999999.999999")
    val limitPrice: BigDecimal? = null,
)

data class OrderCommand(
    val accountId: Long,
    val clientOrderId: UUID,
    val requestHash: String,
    val symbol: String,
    val side: OrderSide,
    val amountCents: Long?,
    val quantity: BigDecimal?,
    // 실제로 잠그는 값. 매수는 현금만, 매도는 수량만 있다
    val reservedCents: Long?,
    val reservedQuantity: BigDecimal?,
    val referencePrice: BigDecimal?,
    val acceptedAt: Instant,
    val eligibleFrom: Instant,
    val orderType: OrderType = OrderType.MARKET,
    val limitPrice: BigDecimal? = null,
    val immediate: LatestBar? = null,
)

object RequestHasher {
    fun hash(
        accountId: Long,
        symbol: String,
        side: OrderSide,
        amountCents: Long?,
        quantity: BigDecimal?,
        limitPrice: BigDecimal? = null,
    ): String {
        val market = "$accountId|${symbol.uppercase()}|$side|${amountCents ?: ""}|${quantity?.stripTrailingZeros()?.toPlainString() ?: ""}"
        val text = if (limitPrice == null) market else "$market|LIMIT|${limitPrice.stripTrailingZeros().toPlainString()}"
        return MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).let { HexFormat.of().formatHex(it) }
    }
}

data class OrderAcceptOutcome(val result: Result, val order: OrderView? = null) {
    enum class Result { CREATED, DUPLICATE, CONFLICT, ACCOUNT_NOT_FOUND }
}

data class OrderView(
    val id: Long,
    val accountId: Long,
    val clientOrderId: UUID,
    val requestHash: String,
    val symbol: String,
    val side: OrderSide,
    val amountCents: Long?,
    val quantity: BigDecimal?,
    val status: OrderStatus,
    val rejectReason: RejectReason? = null,
    val acceptedAt: Instant,
    val eligibleFrom: Instant,
    val closedAt: Instant? = null,
    val fillBarAt: Instant? = null,
    val fillPrice: BigDecimal? = null,
    val fillQuantity: BigDecimal? = null,
    val fillCents: Long? = null,
    val publicationId: Long? = null,
    val signal: SignalType? = null,
    val reservedCents: Long? = null,
    val reservedQuantity: BigDecimal? = null,
    val referencePrice: BigDecimal? = null,
    val orderType: OrderType = OrderType.MARKET,
    val limitPrice: BigDecimal? = null,
) {
    fun toResponse() = OrderResponse(
        id, clientOrderId, symbol, side, amountCents, quantity, status, rejectReason, acceptedAt, eligibleFrom, closedAt,
        fillBarAt, fillPrice, fillQuantity, fillCents, publicationId, signal, reservedCents, reservedQuantity, referencePrice,
        orderType, limitPrice,
    )
}

data class OrderResponse(
    val orderId: Long,
    val clientOrderId: UUID,
    val symbol: String,
    val side: OrderSide,
    val amountCents: Long?,
    val quantity: BigDecimal?,
    val status: OrderStatus,
    val rejectReason: RejectReason?,
    val acceptedAt: Instant,
    val eligibleFrom: Instant,
    val closedAt: Instant?,
    val fillBarAt: Instant?,
    val fillPrice: BigDecimal?,
    val fillQuantity: BigDecimal?,
    val fillCents: Long?,
    val publicationId: Long?,
    val signal: SignalType?,
    val reservedCents: Long?,
    val reservedQuantity: BigDecimal?,
    val referencePrice: BigDecimal?,
    val orderType: OrderType,
    val limitPrice: BigDecimal?,
)

// 시세가 없거나 분할 의심으로 정지 중이면 현재가·평가 금액·손익·수익률은 null
data class PositionView(
    val symbol: String,
    val quantity: BigDecimal,
    val reservedQuantity: BigDecimal,
    val remainingCostCents: Long = 0,
    val avgCostPrice: BigDecimal? = null,
    val currentPrice: BigDecimal? = null,
    val marketValueCents: Long? = null,
    val unrealizedPnlCents: Long? = null,
    val returnRate: Double? = null,
    val halted: Boolean = false,
)

// 시세가 없거나 분할 의심으로 정지 중인 보유 종목이 하나라도 있으면 합계 평가 금액·손익·자산은 null
data class AccountResponse(
    val cashAvailableCents: Long,
    val cashReservedCents: Long,
    val createdAt: Instant,
    val positions: List<PositionView>,
    val totalCostCents: Long = 0,
    val totalMarketValueCents: Long? = null,
    val totalUnrealizedPnlCents: Long? = null,
    val totalEquityCents: Long? = null,
)

data class MinuteBarPoint(
    val barAt: Instant,
    val open: BigDecimal,
    val high: BigDecimal,
    val low: BigDecimal,
    val close: BigDecimal,
    val volume: Long,
)

data class MinuteBarsResponse(
    val symbol: String,
    val days: Int,
    val bars: List<MinuteBarPoint>,
)

// totalCostCents가 0이면 returnRate는 null
data class SignalGroupReport(
    val signal: SignalType,
    val buyOrderCount: Int,
    val totalCostCents: Long,
    val realizedPnlCents: Long,
    val unrealizedPnlCents: Long,
    val totalPnlCents: Long,
    val returnRate: Double?,
    val sellOrderCount: Int,
    val evaluatedSellCount: Int,
    val avgForwardReturn5d: Double?,
)

data class SignalReportSummary(
    val buyOrderCount: Int,
    val totalCostCents: Long,
    val realizedPnlCents: Long,
    val unrealizedPnlCents: Long,
    val totalPnlCents: Long,
    val returnRate: Double?,
    val sellOrderCount: Int,
)

data class SignalReportResponse(val summary: SignalReportSummary, val groups: List<SignalGroupReport>)

data class QuoteResponse(
    val symbol: String,
    val delayedPrice: BigDecimal?,
    val barAt: Instant?,
    // MINUTE_BAR, DAILY_CLOSE, NONE
    val priceSource: String,
    val grade: Grade?,
    val publicationId: Long?,
    val halted: Boolean,
    val estimatedFillBarAt: Instant?,
    val estimatedConfirmAt: Instant?,
)
