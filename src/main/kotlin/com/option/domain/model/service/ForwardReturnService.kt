package com.option.domain.model.service

import com.option.domain.collection.service.JobRunner
import com.option.domain.collection.service.RunContext
import com.option.domain.market.repository.StockDailyRepository
import com.option.domain.market.service.TradingCalendarService
import com.option.domain.market.service.UniverseService
import com.option.domain.market.util.SessionCalendar
import com.option.domain.model.entity.ForwardReturn
import com.option.domain.model.repository.ForwardReturnBatchRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import java.time.LocalDate

// 기준일별 1, 5, 20거래일 뒤 수익률 적재
@Service
class ForwardReturnService(
    private val stockDailyRepository: StockDailyRepository,
    private val forwardReturnBatchRepository: ForwardReturnBatchRepository,
    private val universeService: UniverseService,
    private val tradingCalendarService: TradingCalendarService,
    private val jobRunner: JobRunner,
    private val transactionTemplate: TransactionTemplate,
) {
    // 일봉 수집 직후 매일 부른다. 종목 하나가 실패해도 다음 종목으로 넘어간다
    // 종목 범위는 universe 그대로다
    fun refreshAll(context: RunContext) {
        // 준비 조회가 실패하면 부가 실패 한 건으로 세고 수익률 갱신만 건너뛴다
        var setup: Pair<List<String>, SessionCalendar>? = null
        jobRunner.auxiliary(context, "FORWARD:SETUP") { setup = universeService.symbols() to tradingCalendarService.calendar() }
        val (symbols, calendar) = setup ?: return
        symbols.forEach { symbol ->
            jobRunner.auxiliary(context, "FORWARD:$symbol") { refresh(symbol, calendar) }
        }
    }

    // 아직 r20이 빈 최근 기준일부터만 지우고 다시 넣는다. 표가 빈 종목은 전 기간을 넣는다
    // shortcut: 메워지지 않는 빈 봉이 있으면 매일 다시 쌓는 범위가 계속 늘어난다, 일일 갱신이 느려지면 손본다
    fun refresh(symbol: String, calendar: SessionCalendar) {
        val from = forwardReturnBatchRepository.findRebuildFrom(symbol)
        if (from == null) {
            rebuild(symbol, calendar)
            return
        }
        val bars = stockDailyRepository.findBySymbolAndSessionDateGreaterThanEqualOrderBySessionDate(symbol, from)
        val rows = compute(symbol, bars.map { it.sessionDate to it.closeAdj }, calendar)
        transactionTemplate.executeWithoutResult {
            forwardReturnBatchRepository.deleteBySymbolFrom(symbol, from)
            forwardReturnBatchRepository.insertAll(rows)
        }
    }

    // 분할이나 과거 봉 추가로 수정 종가가 달라졌을 때 종목 전체를 다시 쌓는다
    fun rebuild(symbol: String, calendar: SessionCalendar) {
        val bars = stockDailyRepository.findBySymbolOrderBySessionDate(symbol)
        val rows = compute(symbol, bars.map { it.sessionDate to it.closeAdj }, calendar)
        transactionTemplate.executeWithoutResult {
            forwardReturnBatchRepository.deleteBySymbol(symbol)
            forwardReturnBatchRepository.insertAll(rows)
        }
    }

    companion object {
        // 기준일 뒤 n번째 거래일을 달력에서 찾아 그날 봉으로 수익률을 구한다. 그날 봉이 없으면 null
        fun compute(symbol: String, bars: List<Pair<LocalDate, Double>>, calendar: SessionCalendar): List<ForwardReturn> {
            val closes = bars.toMap()
            fun after(base: Pair<LocalDate, Double>, days: Int): Double? {
                var target = base.first
                repeat(days) { target = calendar.next(target) ?: return null }
                val close = closes[target] ?: return null
                return close / base.second - 1
            }
            return bars.map { bar ->
                ForwardReturn(symbol = symbol, baseSession = bar.first, r1 = after(bar, 1), r5 = after(bar, 5), r20 = after(bar, 20))
            }
        }
    }
}
