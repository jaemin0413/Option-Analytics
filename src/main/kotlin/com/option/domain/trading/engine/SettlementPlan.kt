package com.option.domain.trading.engine

import com.option.domain.trading.repository.FillJdbcRepository
import com.option.domain.trading.repository.FillableOrder
import com.option.domain.trading.repository.FilledOrder
import com.option.domain.trading.repository.LedgerEntry
import com.option.domain.trading.repository.Lot
import com.option.domain.trading.repository.PositionChange
import com.option.domain.trading.repository.PositionKey
import com.option.domain.trading.repository.SymbolHalt
import com.option.domain.trading.vo.LedgerEventType
import com.option.domain.trading.vo.OrderSide
import com.option.domain.trading.vo.RejectReason
import com.option.domain.trading.vo.SignalType
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import java.util.TreeMap

// 계좌 하나의 체결 결과를 메모리에 모았다가 한 번에 저장한다
internal class SettlementPlan(openLots: List<Lot>) {
    // 종목별 FIFO 대기열. openLots는 FIFO 순서로 들어온다
    private val lots = openLots.groupBy { it.symbol }.mapValuesTo(HashMap()) { ArrayDeque(it.value) }
    private val filled = mutableListOf<FilledOrder>()
    private val rejections = mutableListOf<Pair<Long, RejectReason>>()
    private val positions = TreeMap<PositionKey, PositionChange>()
    private val newLots = LinkedHashMap<Long, Lot>()
    private val changedLots = LinkedHashMap<Long, Lot>()
    private val ledger = mutableListOf<LedgerEntry>()
    private val halts = TreeMap<String, SymbolHalt>()
    private var splitGuardSkipped = 0

    fun isHalting(symbol: String) = symbol in halts

    // 이미 정지된 종목의 주문은 halt 없이 부른다
    fun holdSplitSuspect(halt: SymbolHalt? = null) {
        splitGuardSkipped++
        if (halt != null) halts.putIfAbsent(halt.symbol, halt)
    }

    // 예약을 모두 푼다. 매도는 현금이 움직이지 않아 원장이 없다
    fun reject(order: FillableOrder, reason: RejectReason) {
        rejections += order.id to reason
        if (order.side == OrderSide.BUY) {
            val reserved = order.reservedCents!!
            ledger += LedgerEntry(order.accountId, order.id, LedgerEventType.CANCEL_RELEASE, reserved, -reserved)
        } else {
            movePosition(order, PositionChange(released = order.reservedQuantity!!))
        }
    }

    fun fillBuy(order: FillableOrder, quantity: BigDecimal, cents: Long, signal: SignalType) {
        val reserved = order.reservedCents!!
        val lot = Lot(order.id, order.accountId, order.symbol, signal, cents, quantity, cents, 0, order.barAt, order.acceptedAt)
        addFilled(order, quantity, cents, signal)
        movePosition(order, PositionChange(bought = quantity))
        newLots[order.id] = lot
        enqueue(lot)
        ledger += LedgerEntry(order.accountId, order.id, LedgerEventType.FILL_BUY, reserved - cents, -reserved)
    }

    fun fillSell(order: FillableOrder, quantity: BigDecimal, cents: Long, signal: SignalType) {
        addFilled(order, quantity, cents, signal)
        movePosition(order, PositionChange(sold = quantity, released = order.reservedQuantity!!))
        // 이번에 만든 lot은 insert할 때 최신 잔량이 저장된다
        consumeFifo(order.symbol, quantity, cents).filterNot { it.orderId in newLots }.forEach { changedLots[it.orderId] = it }
        ledger += LedgerEntry(order.accountId, order.id, LedgerEventType.FILL_SELL, cents, 0)
    }

    fun save(repository: FillJdbcRepository, closedAt: Instant) {
        repository.markFilled(filled, closedAt)
        repository.markRejected(rejections, closedAt)
        repository.applyPositions(positions)
        repository.insertLots(newLots.values.toList())
        repository.updateLots(changedLots.values.toList())
        repository.applyCash(ledger)
        repository.recordHalts(halts.values.toList())
    }

    fun toResult() = EngineResult(filled = filled.size, rejected = rejections.size, splitGuardSkipped = splitGuardSkipped)

    private fun addFilled(order: FillableOrder, quantity: BigDecimal, cents: Long, signal: SignalType) {
        filled += FilledOrder(order.id, order.barAt, order.openPrice, quantity, cents, order.publicationId, signal)
    }

    private fun movePosition(order: FillableOrder, change: PositionChange) {
        positions.merge(PositionKey(order.accountId, order.symbol), change) { old, new ->
            PositionChange(old.bought + new.bought, old.sold + new.sold, old.released + new.released)
        }
    }

    // FIFO. lot을 다 쓰면 남은 원가를 전부 가져가고, 마지막 lot이 남은 매도 대금을 가져가 합계가 체결액과 같다
    private fun consumeFifo(symbol: String, quantity: BigDecimal, proceeds: Long): List<Lot> {
        val queue = lots[symbol] ?: ArrayDeque()
        var left = quantity
        var proceedsLeft = proceeds
        val used = mutableListOf<Lot>()
        while (left.signum() != 0) {
            val lot = checkNotNull(queue.firstOrNull()) { "lot 잔량이 매도 수량보다 적습니다" }
            val take = left.min(lot.remainingQuantity)
            val cost = if (take.compareTo(lot.remainingQuantity) == 0) {
                lot.remainingCostCents
            } else {
                share(lot.remainingCostCents, take, lot.remainingQuantity)
            }
            left -= take
            val part = if (left.signum() == 0) proceedsLeft else share(proceeds, take, quantity)
            proceedsLeft -= part
            lot.remainingQuantity -= take
            lot.remainingCostCents -= cost
            lot.realizedCents += part - cost
            used += lot
            if (lot.remainingQuantity.signum() == 0) queue.removeFirst()
        }
        return used
    }

    // 새 lot은 대개 맨 뒤라 O(1)이고, 순서가 어긋날 때만 자리를 찾아 끼운다
    private fun enqueue(lot: Lot) {
        val queue = lots.getOrPut(lot.symbol) { ArrayDeque() }
        val last = queue.lastOrNull()
        if (last == null || FIFO.compare(last, lot) < 0) {
            queue.addLast(lot)
        } else {
            queue.add(-queue.binarySearch(lot, FIFO) - 1, lot)
        }
    }

    private fun share(cents: Long, part: BigDecimal, whole: BigDecimal): Long =
        BigDecimal.valueOf(cents).multiply(part).divide(whole, 0, RoundingMode.DOWN).longValueExact()

    private companion object {
        val FIFO = compareBy<Lot>({ it.acquiredAt }, { it.acceptedAt }, { it.orderId })
    }
}
