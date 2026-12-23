package com.option.domain.trading.service

import com.option.domain.market.repository.MarketSessionRepository
import com.option.domain.model.calculator.ta.Grade
import com.option.domain.trading.dto.AccountResponse
import com.option.domain.trading.dto.CreateAccountRequest
import com.option.domain.trading.dto.OrderAcceptOutcome
import com.option.domain.trading.dto.OrderCommand
import com.option.domain.trading.dto.OrderResponse
import com.option.domain.trading.dto.PlaceOrderRequest
import com.option.domain.trading.dto.QuoteResponse
import com.option.domain.trading.dto.RequestHasher
import com.option.domain.trading.dto.SignalGroupReport
import com.option.domain.trading.dto.SignalReportResponse
import com.option.domain.trading.dto.SignalReportSummary
import com.option.domain.trading.intake.OrderIntake
import com.option.domain.trading.repository.FillJdbcRepository
import com.option.domain.trading.repository.ReportLot
import com.option.domain.trading.repository.TradingJdbcRepository
import com.option.domain.trading.repository.TradingReportJdbcRepository
import com.option.domain.trading.vo.OrderSide
import com.option.domain.trading.vo.SignalType
import com.option.global.properties.TradingProperties
import com.option.global.apiPayLoad.error.AuthErrorCode
import com.option.global.apiPayLoad.error.TradingErrorCode
import com.option.global.apiPayLoad.exception.BusinessException
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.CompletableFuture

@Service
@Transactional(readOnly = true)
class TradingService(
    private val repository: TradingJdbcRepository,
    private val orderIntake: OrderIntake,
    private val marketSessions: MarketSessionRepository,
    private val clock: Clock,
    private val symbolCache: TradingSymbolCache,
    private val reports: TradingReportJdbcRepository,
    private val fills: FillJdbcRepository,
    private val properties: TradingProperties,
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    @Transactional
    fun createAccount(accountId: Long, request: CreateAccountRequest): AccountResponse {
        if (!repository.lockUser(accountId)) throw BusinessException(AuthErrorCode.USER_NOT_FOUND)
        if (!repository.createAccount(accountId, request.initialCashCents)) {
            throw BusinessException(TradingErrorCode.ACCOUNT_ALREADY_EXISTS)
        }
        return getAccount(accountId)
    }

    fun getAccount(accountId: Long): AccountResponse =
        repository.findAccountWithPositions(accountId) ?: throw BusinessException(TradingErrorCode.ACCOUNT_NOT_FOUND)

    // 접수를 기다리는 동안 DB 커넥션을 잡지 않는다. 트랜잭션은 intake가 연다
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    fun placeOrder(accountId: Long, request: PlaceOrderRequest): CompletableFuture<OrderAcceptOutcome> {
        val valid = when (request.side) {
            OrderSide.BUY -> request.amountCents != null && request.quantity == null
            OrderSide.SELL -> request.quantity != null && request.amountCents == null
        }
        if (!valid) throw BusinessException(TradingErrorCode.INVALID_ORDER)

        val symbol = request.symbol.uppercase()
        val requestHash = RequestHasher.hash(accountId, symbol, request.side, request.amountCents, request.quantity)
        // 매도는 막지 않는다. 유니버스에서 빠진 보유 종목도 팔 수 있어야 하고, 보유 수량은 접수가 확인한다
        if (request.side == OrderSide.BUY && !symbolCache.isAllowed(symbol)) {
            // 유니버스에서 빠지기 전에 접수한 주문의 재시도는 원래 결과를 돌려준다
            val found = try {
                repository.findOrder(accountId, request.clientOrderId)
            } catch (e: DataAccessResourceFailureException) {
                logger.warn("주문 조회 실패", e)
                throw BusinessException(TradingErrorCode.INTAKE_TIMEOUT)
            }
            val existing = found ?: throw BusinessException(TradingErrorCode.UNKNOWN_SYMBOL)
            val outcome = if (existing.requestHash == requestHash) {
                OrderAcceptOutcome(OrderAcceptOutcome.Result.DUPLICATE, existing)
            } else {
                OrderAcceptOutcome(OrderAcceptOutcome.Result.CONFLICT)
            }
            return CompletableFuture.completedFuture(outcome)
        }

        val acceptedAt = clock.instant().truncatedTo(ChronoUnit.MICROS)
        return orderIntake.submit(
            OrderCommand(
                accountId = accountId,
                clientOrderId = request.clientOrderId,
                requestHash = requestHash,
                symbol = symbol,
                side = request.side,
                amountCents = request.amountCents,
                quantity = request.quantity?.setScale(6),
                acceptedAt = acceptedAt,
                eligibleFrom = eligibleFrom(acceptedAt),
            ),
        )
    }

    fun getOrder(accountId: Long, clientOrderId: UUID): OrderResponse =
        repository.findOrder(accountId, clientOrderId)?.toResponse() ?: throw BusinessException(TradingErrorCode.ORDER_NOT_FOUND)

    fun listOrders(accountId: Long, limit: Int): List<OrderResponse> =
        repository.findOrders(accountId, limit.coerceIn(1, 200)).map { it.toResponse() }

    @Transactional
    fun cancelOrder(accountId: Long, clientOrderId: UUID): OrderResponse =
        repository.cancelOrder(accountId, clientOrderId, { clock.instant().truncatedTo(ChronoUnit.MICROS) }, ::cancelDeadline).toResponse()

    // lot, 가격, 매도 통계를 같은 시점으로 읽는다
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun getSignalReport(accountId: Long): SignalReportResponse {
        if (!reports.existsAccount(accountId)) throw BusinessException(TradingErrorCode.ACCOUNT_NOT_FOUND)
        val lots = reports.findLots(accountId)
        val prices = reports.findLatestPrices(lots.filter { it.remainingQuantity.signum() > 0 }.map { it.symbol }.distinct())
        val sells = reports.findSellStats(accountId).associateBy { it.signal }

        val groups = SignalType.entries.map { signal ->
            val own = lots.filter { it.signal == signal }
            val cost = own.sumOf { it.costCents }
            val realized = own.sumOf { it.realizedCents }
            val unrealized = own.sumOf { unrealizedCents(it, prices[it.symbol]?.price) }
            val sell = sells[signal]
            SignalGroupReport(
                signal = signal,
                buyOrderCount = own.size,
                totalCostCents = cost,
                realizedPnlCents = realized,
                unrealizedPnlCents = unrealized,
                totalPnlCents = realized + unrealized,
                returnRate = returnRate(realized + unrealized, cost),
                sellOrderCount = sell?.sellCount ?: 0,
                evaluatedSellCount = sell?.evaluatedCount ?: 0,
                avgForwardReturn5d = sell?.avgForwardR5,
            )
        }
        val cost = groups.sumOf { it.totalCostCents }
        val total = groups.sumOf { it.totalPnlCents }
        val summary = SignalReportSummary(
            buyOrderCount = groups.sumOf { it.buyOrderCount },
            totalCostCents = cost,
            realizedPnlCents = groups.sumOf { it.realizedPnlCents },
            unrealizedPnlCents = groups.sumOf { it.unrealizedPnlCents },
            totalPnlCents = total,
            returnRate = returnRate(total, cost),
            sellOrderCount = groups.sumOf { it.sellOrderCount },
        )
        return SignalReportResponse(summary, groups)
    }

    fun getQuote(symbol: String): QuoteResponse {
        val ticker = symbol.uppercase()
        val now = clock.instant()
        val price = reports.findLatestPrices(listOf(ticker))[ticker]
        val (publicationId, grade) = reports.findLatestGrade(ticker, now)
        // 지금 접수하면 체결될 분봉과, 그 분봉이 지연 수집되는 시각
        val eligibleFrom = eligibleFrom(now)
        val fillBarAt = marketSessions.findFirstByCloseAtAfterOrderByOpenAt(eligibleFrom)?.let { maxOf(eligibleFrom, it.openAt) }
        return QuoteResponse(
            symbol = ticker,
            delayedPrice = price?.price,
            barAt = price?.barAt,
            priceSource = when {
                price == null -> "NONE"
                price.barAt != null -> "MINUTE_BAR"
                else -> "DAILY_CLOSE"
            },
            grade = grade?.let(Grade::valueOf),
            publicationId = publicationId,
            halted = fills.isHalted(ticker),
            estimatedFillBarAt = fillBarAt,
            estimatedConfirmAt = fillBarAt?.plus(properties.minuteBar.delayMinutes, ChronoUnit.MINUTES),
        )
    }

    private fun eligibleFrom(acceptedAt: Instant): Instant = acceptedAt.truncatedTo(ChronoUnit.MINUTES).plusSeconds(60)

    // 가격을 모르면 평가손익은 0이다
    private fun unrealizedCents(lot: ReportLot, price: BigDecimal?): Long {
        if (price == null || lot.remainingQuantity.signum() == 0) return 0
        val value = lot.remainingQuantity.multiply(price).movePointRight(2).setScale(0, RoundingMode.HALF_UP).longValueExact()
        return value - lot.remainingCostCents
    }

    private fun returnRate(pnlCents: Long, costCents: Long): Double? =
        if (costCents == 0L) null else pnlCents.toDouble() / costCents

    // 장중 접수는 체결 가능 시각까지, 장외 접수는 그 뒤 첫 개장까지. 주문 시각 기준이라 마감 뒤에 다시 열리지 않는다
    private fun cancelDeadline(eligibleFrom: Instant): Instant {
        val session = marketSessions.findFirstByCloseAtAfterOrderByOpenAt(eligibleFrom) ?: return eligibleFrom
        return maxOf(eligibleFrom, session.openAt)
    }
}
