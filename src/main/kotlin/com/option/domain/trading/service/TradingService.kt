package com.option.domain.trading.service

import com.option.domain.market.entity.MarketSession
import com.option.domain.market.repository.MarketSessionRepository
import com.option.domain.market.repository.MinuteBarJdbcRepository
import com.option.domain.model.calculator.ta.Grade
import com.option.domain.trading.dto.AccountResponse
import com.option.domain.trading.dto.CreateAccountRequest
import com.option.domain.trading.dto.MinuteBarPoint
import com.option.domain.trading.dto.MinuteBarsResponse
import com.option.domain.trading.dto.OrderAcceptOutcome
import com.option.domain.trading.dto.OrderCommand
import com.option.domain.trading.dto.OrderResponse
import com.option.domain.trading.dto.PlaceOrderRequest
import com.option.domain.trading.dto.PositionView
import com.option.domain.trading.dto.QuoteResponse
import com.option.domain.trading.dto.RequestHasher
import com.option.domain.trading.dto.SignalGroupReport
import com.option.domain.trading.dto.SignalReportResponse
import com.option.domain.trading.dto.SignalReportSummary
import com.option.domain.trading.engine.isSplitSuspected
import com.option.domain.trading.intake.OrderIntake
import com.option.domain.trading.repository.FillJdbcRepository
import com.option.domain.trading.repository.LatestBar
import com.option.domain.trading.repository.ReportLot
import com.option.domain.trading.repository.TradingJdbcRepository
import com.option.domain.trading.repository.TradingReportJdbcRepository
import com.option.domain.trading.vo.OrderSide
import com.option.domain.trading.vo.OrderType
import com.option.domain.trading.vo.SignalType
import com.option.global.properties.TradingProperties
import com.option.global.apiPayLoad.error.AuthErrorCode
import com.option.global.apiPayLoad.error.TradingErrorCode
import com.option.global.apiPayLoad.exception.BusinessException
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.dao.QueryTimeoutException
import org.springframework.data.domain.Limit
import org.springframework.stereotype.Service
import org.springframework.transaction.CannotCreateTransactionException
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionTimedOutException
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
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
    private val minuteBars: MinuteBarJdbcRepository,
    transactionManager: PlatformTransactionManager,
) {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val quoteTransaction = TransactionTemplate(transactionManager).apply {
        isReadOnly = true
        timeout = properties.intake.txTimeoutSeconds
    }

    @Transactional
    fun createAccount(accountId: Long, request: CreateAccountRequest): AccountResponse {
        if (!repository.lockUser(accountId)) throw BusinessException(AuthErrorCode.USER_NOT_FOUND)
        if (!repository.createAccount(accountId, request.initialCashCents)) {
            throw BusinessException(TradingErrorCode.ACCOUNT_ALREADY_EXISTS)
        }
        return getAccount(accountId)
    }

    // 계좌·보유·lot·시세를 같은 시점으로 읽는다
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun getAccount(accountId: Long): AccountResponse {
        val account = repository.findAccountWithPositions(accountId)
            ?: throw BusinessException(TradingErrorCode.ACCOUNT_NOT_FOUND)
        val costs = reports.findRemainingCosts(accountId)
        val symbols = account.positions.map { it.symbol }
        val halted = fills.findHalted(symbols)
        // 분할 의심 종목은 수량과 시세의 기준이 달라 평가하지 않는다
        val prices = reports.findLatestPrices(symbols - halted)
        val positions = account.positions.map {
            valued(it, costs[it.symbol] ?: 0, prices[it.symbol]?.price).copy(halted = it.symbol in halted)
        }
        val totalCost = positions.sumOf { it.remainingCostCents }
        // 시세 없는 종목을 0원으로 더하지 않는다
        val totalValue = if (positions.all { it.marketValueCents != null }) positions.sumOf { it.marketValueCents!! } else null
        return account.copy(
            positions = positions,
            totalCostCents = totalCost,
            totalMarketValueCents = totalValue,
            totalUnrealizedPnlCents = totalValue?.let { it - totalCost },
            totalEquityCents = totalValue?.let { account.cashAvailableCents + account.cashReservedCents + it },
        )
    }

    private fun valued(position: PositionView, costCents: Long, price: BigDecimal?): PositionView {
        val value = price?.let { marketValueCents(position.quantity, it) }
        val pnl = value?.let { it - costCents }
        return position.copy(
            remainingCostCents = costCents,
            avgCostPrice = if (position.quantity.signum() > 0) {
                BigDecimal.valueOf(costCents, 2).divide(position.quantity, 6, RoundingMode.HALF_UP)
            } else {
                null
            },
            currentPrice = price,
            marketValueCents = value,
            unrealizedPnlCents = pnl,
            returnRate = pnl?.let { returnRate(it, costCents) },
        )
    }

    // 접수를 기다리는 동안 DB 커넥션을 잡지 않는다. 트랜잭션은 intake가 연다
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    fun placeOrder(accountId: Long, request: PlaceOrderRequest): CompletableFuture<OrderAcceptOutcome> {
        val orderType = request.orderType ?: OrderType.MARKET
        if ((request.amountCents == null) == (request.quantity == null) ||
            (orderType == OrderType.LIMIT) != (request.limitPrice != null)
        ) {
            throw BusinessException(TradingErrorCode.INVALID_ORDER)
        }

        val symbol = request.symbol.uppercase()
        val requestHash = RequestHasher.hash(accountId, symbol, request.side, request.amountCents, request.quantity, request.limitPrice)
        // 매도는 막지 않는다. 유니버스에서 빠진 보유 종목도 팔 수 있어야 하고, 보유 수량은 접수가 확인한다
        if (request.side == OrderSide.BUY && !symbolCache.isAllowed(symbol)) {
            return replayOrThrow(accountId, request.clientOrderId, requestHash, BusinessException(TradingErrorCode.UNKNOWN_SYMBOL))
        }
        val acceptedAt = clock.instant().truncatedTo(ChronoUnit.MICROS)
        val (session, immediate) = readForIntake {
            quoteTransaction.execute {
                val session = marketSessions.findFirstByCloseAtAfterOrderByOpenAt(acceptedAt)
                session to if (orderType == OrderType.MARKET) immediateBar(symbol, session, acceptedAt) else null
            }!!
        }
        val reservation = try {
            reserve(symbol, request, immediate?.price)
        } catch (e: BusinessException) {
            // DB 장애면 다시 조회해도 커넥션 대기만 두 배가 된다
            if (e.errorCode == TradingErrorCode.INTAKE_TIMEOUT) throw e
            return replayOrThrow(accountId, request.clientOrderId, requestHash, e)
        }

        return orderIntake.submit(
            OrderCommand(
                accountId = accountId,
                clientOrderId = request.clientOrderId,
                requestHash = requestHash,
                symbol = symbol,
                side = request.side,
                amountCents = request.amountCents,
                quantity = request.quantity?.setScale(6),
                reservedCents = reservation.cents,
                reservedQuantity = reservation.quantity,
                referencePrice = reservation.referencePrice,
                acceptedAt = acceptedAt,
                eligibleFrom = immediate?.barAt ?: eligibleFrom(session, acceptedAt),
                orderType = orderType,
                limitPrice = request.limitPrice?.setScale(6),
                immediate = immediate,
            ),
        )
    }

    // 거절하기 전에 이미 접수한 주문인지 본다. 그 뒤 종목이 빠지거나 시세가 바뀌어도 재시도는 원래 결과를 돌려준다
    private fun replayOrThrow(
        accountId: Long,
        clientOrderId: UUID,
        requestHash: String,
        rejection: BusinessException,
    ): CompletableFuture<OrderAcceptOutcome> {
        val existing = readForIntake { quoteTransaction.execute { repository.findOrder(accountId, clientOrderId) } } ?: throw rejection
        val outcome = if (existing.requestHash == requestHash) {
            OrderAcceptOutcome(OrderAcceptOutcome.Result.DUPLICATE, existing)
        } else {
            OrderAcceptOutcome(OrderAcceptOutcome.Result.CONFLICT)
        }
        return CompletableFuture.completedFuture(outcome)
    }

    private fun <T> readForIntake(read: () -> T): T = try {
        read()
    } catch (e: DataAccessResourceFailureException) {
        throw intakeTimeout(e)
    } catch (e: QueryTimeoutException) {
        throw intakeTimeout(e)
    } catch (e: TransactionTimedOutException) {
        throw intakeTimeout(e)
    } catch (e: CannotCreateTransactionException) {
        throw intakeTimeout(e)
    }

    private fun intakeTimeout(cause: Exception): BusinessException {
        logger.warn("접수 전 조회 실패", cause)
        return BusinessException(TradingErrorCode.INTAKE_TIMEOUT)
    }

    private class Reservation(val cents: Long? = null, val quantity: BigDecimal? = null, val referencePrice: BigDecimal? = null)

    private fun reserve(symbol: String, request: PlaceOrderRequest, fillPrice: BigDecimal?): Reservation {
        val amount = request.amountCents
        val quantity = request.quantity?.setScale(6)
        return when {
            request.side == OrderSide.BUY && amount != null -> Reservation(cents = amount)
            request.side == OrderSide.SELL && quantity != null -> Reservation(quantity = quantity)
            else -> {
                val limit = request.limitPrice?.setScale(6)
                val price = limit ?: fillPrice ?: referencePrice(symbol)
                val buffer = if (limit != null || fillPrice != null) BigDecimal.ZERO else BigDecimal.valueOf(properties.order.bufferRatio)
                val reference = price.takeIf { limit == null }
                if (quantity != null) {
                    val cents = quantity.multiply(price).multiply(BigDecimal.ONE + buffer)
                        .movePointRight(2).setScale(0, RoundingMode.CEILING)
                    if (cents < MIN_ORDER_CENTS || cents > MAX_CENTS) throw BusinessException(TradingErrorCode.INVALID_ORDER)
                    Reservation(cents = cents.longValueExact(), referencePrice = reference)
                } else {
                    val reserved = BigDecimal.valueOf(amount!!, 2)
                        .divide(price.multiply(BigDecimal.ONE - buffer), 6, RoundingMode.CEILING)
                    if (reserved > MAX_QUANTITY) throw BusinessException(TradingErrorCode.INVALID_ORDER)
                    Reservation(quantity = reserved, referencePrice = reference)
                }
            }
        }
    }

    // 짧은 트랜잭션으로 읽어 접수를 기다리기 전에 커넥션을 돌려준다
    private fun referencePrice(symbol: String): BigDecimal = readForIntake {
        quoteTransaction.execute {
            if (fills.isHalted(symbol)) throw BusinessException(TradingErrorCode.SYMBOL_HALTED)
            // reference_price에 저장하는 값으로 예약을 계산한다
            reports.findLatestPrices(listOf(symbol))[symbol]?.price?.setScale(6, RoundingMode.HALF_UP)
                ?.takeIf { it.signum() > 0 } ?: throw BusinessException(TradingErrorCode.PRICE_UNAVAILABLE)
        }!!
    }

    private fun immediateBar(symbol: String, session: MarketSession?, now: Instant): LatestBar? {
        if (session == null || now < session.openAt) return null
        val newest = now.truncatedTo(ChronoUnit.MINUTES).minus(properties.minuteBar.delayMinutes, ChronoUnit.MINUTES)
        if (newest < session.openAt) return null
        val oldest = maxOf(session.openAt, newest.minus(properties.minuteBar.lateArrivalMinutes, ChronoUnit.MINUTES))
        return fills.latestBar(symbol, oldest, newest, now)?.takeIf {
            !it.halted && (it.splitCleared || !isSplitSuspected(it.dayOpen, it.previousClose, properties.fill.splitGuardRatio))
        }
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
        val held = lots.filter { it.remainingQuantity.signum() > 0 }.map { it.symbol }.distinct()
        val prices = reports.findLatestPrices(held - fills.findHalted(held))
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
        val (publicationId, grade) = reports.findLatestGrade(ticker, now)
        // 지금 접수하면 체결될 분봉과, 그 분봉이 지연 수집되는 시각. 즉시 체결이면 확정은 지금이다
        val session = marketSessions.findFirstByCloseAtAfterOrderByOpenAt(now)
        val immediate = immediateBar(ticker, session, now)
        val price = if (immediate == null) reports.findLatestPrices(listOf(ticker))[ticker] else null
        val eligibleFrom = eligibleFrom(session, now)
        val fillBarAt = immediate?.barAt
            ?: marketSessions.findFirstByCloseAtAfterOrderByOpenAt(eligibleFrom)?.let { maxOf(eligibleFrom, it.openAt) }
        return QuoteResponse(
            symbol = ticker,
            delayedPrice = immediate?.price ?: price?.price,
            barAt = immediate?.barAt ?: price?.barAt,
            priceSource = when {
                immediate != null || price?.barAt != null -> "MINUTE_BAR"
                price == null -> "NONE"
                else -> "DAILY_CLOSE"
            },
            grade = grade?.let(Grade::valueOf),
            publicationId = publicationId,
            halted = fills.isHalted(ticker),
            estimatedFillBarAt = fillBarAt,
            estimatedConfirmAt = if (immediate != null) {
                now
            } else {
                fillBarAt?.plus(properties.minuteBar.settlementDelayMinutes, ChronoUnit.MINUTES)
            },
        )
    }

    // 최근 days거래일의 분봉. 거래일 자료가 없으면 달력 기준 days일
    fun getMinuteBars(symbol: String, days: Int): MinuteBarsResponse {
        val ticker = symbol.uppercase()
        val window = days.coerceIn(1, properties.minuteBar.retentionDays)
        // 수집이 지연된 만큼 늦춰 센다. 아니면 개장 직후 봉이 없는 오늘을 거래일로 센다
        val asOf = clock.instant().truncatedTo(ChronoUnit.MINUTES).minus(properties.minuteBar.delayMinutes, ChronoUnit.MINUTES)
        val from = marketSessions.findByOpenAtLessThanEqualOrderBySessionDateDesc(asOf, Limit.of(window)).lastOrNull()?.openAt
            ?: asOf.minus(window.toLong(), ChronoUnit.DAYS)
        val bars = minuteBars.findBars(ticker, from)
            .map { MinuteBarPoint(it.barAt, it.openPrice, it.highPrice, it.lowPrice, it.closePrice, it.volume) }
        return MinuteBarsResponse(ticker, window, bars)
    }

    private fun eligibleFrom(session: MarketSession?, acceptedAt: Instant): Instant {
        val delayed = acceptedAt.minus(properties.minuteBar.delayMinutes, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.MINUTES).plusSeconds(60)
        return session?.let { maxOf(delayed, it.openAt) } ?: delayed
    }

    // 가격을 모르면 평가손익은 0이다
    private fun unrealizedCents(lot: ReportLot, price: BigDecimal?): Long {
        if (price == null || lot.remainingQuantity.signum() == 0) return 0
        return marketValueCents(lot.remainingQuantity, price) - lot.remainingCostCents
    }

    private fun marketValueCents(quantity: BigDecimal, price: BigDecimal): Long =
        quantity.multiply(price).movePointRight(2).setScale(0, RoundingMode.HALF_UP).longValueExact()

    private fun returnRate(pnlCents: Long, costCents: Long): Double? =
        if (costCents == 0L) null else pnlCents.toDouble() / costCents

    private fun cancelDeadline(eligibleFrom: Instant): Instant {
        val session = marketSessions.findFirstByCloseAtAfterOrderByOpenAt(eligibleFrom)
        val fillBarAt = session?.let { maxOf(eligibleFrom, it.openAt) } ?: eligibleFrom
        return fillBarAt.plus(properties.minuteBar.delayMinutes, ChronoUnit.MINUTES)
    }

    private companion object {
        val MIN_ORDER_CENTS: BigDecimal = BigDecimal.valueOf(100)
        val MAX_CENTS: BigDecimal = BigDecimal.valueOf(Long.MAX_VALUE)

        // NUMERIC(18,6)의 상한
        val MAX_QUANTITY = BigDecimal("999999999999.999999")
    }
}
