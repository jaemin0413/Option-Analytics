package com.option.domain.trading.engine

import com.option.domain.market.util.MarketTime
import com.option.domain.model.calculator.ta.Grade
import com.option.domain.trading.dto.OrderView
import com.option.domain.trading.repository.FillJdbcRepository
import com.option.domain.trading.repository.FillableOrder
import com.option.domain.trading.repository.LatestBar
import com.option.domain.trading.repository.LedgerEntry
import com.option.domain.trading.repository.PositionKey
import com.option.domain.trading.repository.SymbolHalt
import com.option.domain.trading.vo.LedgerEventType
import com.option.domain.trading.vo.OrderSide
import com.option.domain.trading.vo.RejectReason
import com.option.domain.trading.vo.SignalType
import com.option.global.properties.TradingProperties
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.dao.InvalidDataAccessResourceUsageException
import org.springframework.stereotype.Component
import org.springframework.transaction.CannotCreateTransactionException
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.math.RoundingMode
import java.sql.SQLException
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.TreeMap
import java.util.function.Supplier

// 당일 첫 봉이 전일 종가에서 기준 비율 이상 벌어지면 분할로 의심한다
internal fun isSplitSuspected(dayOpen: BigDecimal, previous: BigDecimal?, ratio: Double): Boolean {
    if (previous == null || previous.signum() <= 0) return false
    return (dayOpen - previous).abs() >= previous.multiply(BigDecimal.valueOf(ratio))
}

data class EngineResult(
    var filled: Int = 0,
    var rejected: Int = 0,
    var expired: Int = 0,
    var splitGuardSkipped: Int = 0,
    val failedAccountIds: MutableList<Long> = mutableListOf(),
)

// 계좌 하나가 트랜잭션 하나다
// shortcut: 계좌를 하나씩 순회한다. 부하 테스트에서 병목을 확인하면 청크·SKIP LOCKED 2차 패스·반분 격리를 넣는다
@Component
class FillEngine(
    private val repository: FillJdbcRepository,
    private val properties: TradingProperties,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager,
    meterRegistry: MeterRegistry,
) {
    private val logger = LoggerFactory.getLogger(FillEngine::class.java)
    private val accountTransaction = TransactionTemplate(transactionManager).apply {
        propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
    }
    private val accountTimer = meterRegistry.timer("trading.fill.account.duration")
    private val filledCounter = meterRegistry.counter("trading.fill.orders.filled")

    // accountHook은 쓰기 뒤 커밋 전에 불린다. 테스트에서 불량 계좌를 주입하는 자리
    fun fill(watermark: Instant, accountHook: (Long) -> Unit = {}): EngineResult {
        haltHeldSplits(watermark)
        val result = forEachAccount(watermark) { accountId -> fillAccount(accountId, watermark).also { accountHook(accountId) } }
        if (result.splitGuardSkipped > 0) logger.warn("주식분할 의심으로 체결 보류 {}건", result.splitGuardSkipped)
        return result
    }

    fun fillNow(order: OrderView, bar: LatestBar) {
        val fillable = FillableOrder(
            order.id, order.accountId, order.symbol, order.side, order.amountCents, order.quantity, order.reservedCents,
            order.reservedQuantity, bar.barAt, bar.price, bar.dayOpen, bar.previousClose, bar.publicationId, bar.grade,
            order.acceptedAt, bar.halted, bar.splitCleared,
        )
        val sell = order.side == OrderSide.SELL
        val plan = SettlementPlan(if (sell) repository.openLots(order.accountId, listOf(order.symbol)) else emptyList())
        if (sell) settleSell(fillable, plan) else settleBuy(fillable, plan)
        plan.save(repository, now())
    }

    // cutoff는 마지막 정규장 봉 시각(보통 15:59 ET)이다. 마감 시각을 넘기면 다음 거래일 주문까지 만료된다
    fun expireOrders(cutoff: Instant): EngineResult =
        forEachAccount(cutoff) { accountId -> expireAccount(accountId, cutoff) }

    private fun forEachAccount(cutoff: Instant, work: (Long) -> EngineResult): EngineResult {
        val total = EngineResult()
        for (accountId in repository.candidateAccounts(cutoff)) {
            try {
                total += inAccountTransaction(accountId, work)
            } catch (e: RuntimeException) {
                if (isInfrastructureFailure(e)) throw e
                total.failedAccountIds += accountId
                logger.error("계좌 {} 처리 실패", accountId, e)
            }
        }
        return total
    }

    // 커밋에 성공한 계좌만 결과가 돌아온다
    private fun inAccountTransaction(accountId: Long, work: (Long) -> EngineResult): EngineResult {
        val result = accountTimer.record(
            Supplier {
                accountTransaction.execute { if (repository.lockAccount(accountId)) work(accountId) else EngineResult() }!!
            },
        )!!
        filledCounter.increment(result.filled.toDouble())
        return result
    }

    private operator fun EngineResult.plusAssign(other: EngineResult) {
        filled += other.filled
        rejected += other.rejected
        expired += other.expired
        splitGuardSkipped += other.splitGuardSkipped
    }

    // 인프라 장애는 다음 계좌도 실패하므로 바로 던진다. 잠금 충돌 같은 나머지는 그 계좌만 실패로 남긴다
    private fun isInfrastructureFailure(e: RuntimeException): Boolean {
        val causes = generateSequence<Throwable>(e) { it.cause }.toList()
        val states = causes.filterIsInstance<SQLException>().mapNotNull { it.sqlState }
        return causes.any {
            // BadSqlGrammarException은 InvalidDataAccessResourceUsageException의 하위 타입이다
            it is DataAccessResourceFailureException || it is InvalidDataAccessResourceUsageException ||
                it is CannotCreateTransactionException
        } || states.any { state -> FATAL_SQL_STATE_PREFIXES.any(state::startsWith) }
    }

    // 주문이 없어도 보유 종목의 분할은 잡아야 평가와 다음 매도가 틀어지지 않는다
    private fun haltHeldSplits(watermark: Instant) {
        val halts = repository.heldDayOpens(watermark)
            .filter { isSplitSuspected(it.dayOpen, it.previousClose, properties.fill.splitGuardRatio) }
            .distinctBy { it.symbol }
            .map { splitHalt(it.symbol, it.barAt, it.previousClose!!, it.dayOpen) }
        if (repository.recordHalts(halts) > 0) logger.warn("주식분할 의심으로 보유 종목 정지 {}", halts.map { it.symbol })
    }

    private fun fillAccount(accountId: Long, watermark: Instant): EngineResult {
        val orders = repository.fillableOrders(accountId, watermark)
        val sellSymbols = orders.filter { it.side == OrderSide.SELL }.map { it.symbol }.distinct()
        val plan = SettlementPlan(if (sellSymbols.isEmpty()) emptyList() else repository.openLots(accountId, sellSymbols))

        for (order in orders) {
            when {
                order.halted || plan.isHalting(order.symbol) -> plan.holdSplitSuspect()
                !order.splitCleared && isSplitSuspected(order.dayOpen, order.previousClose, properties.fill.splitGuardRatio) ->
                    plan.holdSplitSuspect(splitHalt(order.symbol, order.barAt, order.previousClose!!, order.dayOpen))
                order.side == OrderSide.BUY -> settleBuy(order, plan)
                else -> settleSell(order, plan)
            }
        }

        plan.save(repository, now())
        return plan.toResult()
    }

    private fun settleBuy(order: FillableOrder, plan: SettlementPlan) {
        val quantity = order.quantity ?: quantityFor(order.amountCents!!, order.fillPrice)
        val cents = quantity.multiply(order.fillPrice).movePointRight(2).setScale(0, RoundingMode.HALF_UP)
        when {
            // 금액 매수는 수량을 내림하므로 여기에 걸리지 않는다. 큰 값이 Long을 넘기 전에 비교한다
            cents > BigDecimal.valueOf(order.reservedCents!!) -> plan.reject(order, RejectReason.PRICE_BUFFER_EXCEEDED)
            cents.signum() == 0 -> plan.reject(order, RejectReason.ZERO_FILL)
            else -> plan.fillBuy(order, quantity, cents.longValueExact(), toSignal(order.side, order.grade))
        }
    }

    private fun settleSell(order: FillableOrder, plan: SettlementPlan) {
        val quantity = order.quantity ?: quantityFor(order.amountCents!!, order.fillPrice)
        if (quantity > order.reservedQuantity!!) return plan.reject(order, RejectReason.PRICE_BUFFER_EXCEEDED)
        val cents = calcSellCents(quantity, order.fillPrice)
        // 수량 매도는 0센트여도 체결한다
        if (order.amountCents != null && cents == 0L) return plan.reject(order, RejectReason.ZERO_FILL)
        plan.fillSell(order, quantity, cents, toSignal(order.side, order.grade))
    }

    private fun quantityFor(amountCents: Long, price: BigDecimal): BigDecimal =
        BigDecimal.valueOf(amountCents, 2).divide(price, 6, RoundingMode.DOWN)

    private fun calcSellCents(quantity: BigDecimal, price: BigDecimal): Long =
        quantity.multiply(price).movePointRight(2).setScale(0, RoundingMode.DOWN).longValueExact()

    private fun splitHalt(symbol: String, barAt: Instant, previous: BigDecimal, dayOpen: BigDecimal) = SymbolHalt(
        symbol = symbol,
        reason = "SPLIT_SUSPECTED",
        detectedAt = now(),
        detectedDate = barAt.atZone(MarketTime.ET).toLocalDate(),
        referencePrice = previous,
        observedPrice = dayOpen,
    )

    private fun toSignal(side: OrderSide, grade: String?): SignalType {
        val up = when (grade?.let(Grade::valueOf)) {
            Grade.STRONG_UP, Grade.UP -> true
            Grade.STRONG_DOWN, Grade.DOWN -> false
            else -> return SignalType.NEUTRAL
        }
        return if (up == (side == OrderSide.BUY)) SignalType.FOLLOW else SignalType.CONTRARIAN
    }

    private fun expireAccount(accountId: Long, cutoff: Instant): EngineResult {
        val expired = repository.expire(accountId, cutoff, now())
        val sells = TreeMap<PositionKey, BigDecimal>()
        expired.filter { it.side == OrderSide.SELL }
            .forEach { sells.merge(PositionKey(it.accountId, it.symbol), it.reservedQuantity!!, BigDecimal::add) }
        repository.releasePositions(sells)
        repository.applyCash(
            expired.filter { it.side == OrderSide.BUY }
                .map { LedgerEntry(it.accountId, it.id, LedgerEventType.EXPIRE_RELEASE, it.reservedCents!!, -it.reservedCents) },
        )
        return EngineResult(expired = expired.size)
    }

    private fun now(): Instant = clock.instant().truncatedTo(ChronoUnit.MICROS)

    private companion object {
        val FATAL_SQL_STATE_PREFIXES = listOf("08", "42", "53", "57P01", "57P02", "57P03")
    }
}
