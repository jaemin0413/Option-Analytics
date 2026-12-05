package com.option.domain.model.service

import com.option.domain.market.repository.InstrumentRepository
import com.option.domain.market.repository.MacroDailyRepository
import com.option.domain.market.repository.StockDailyRepository
import com.option.domain.market.util.SessionCalendar
import com.option.domain.market.vo.MacroSeries
import com.option.domain.market.vo.SymbolGroup
import com.option.domain.model.calculator.Breadth
import com.option.domain.model.calculator.MarketBreadthCalculator
import com.option.domain.model.calculator.ta.Bar
import com.option.domain.model.calculator.ta.IndicatorSeries
import org.springframework.stereotype.Service
import java.time.LocalDate

// 기술적 분석 입력. 일일 발표와 백테스트가 같은 시계열과 같은 시장 입력을 쓴다
@Service
class TaSeriesService(
    private val stockDailyRepository: StockDailyRepository,
    private val macroDailyRepository: MacroDailyRepository,
    private val instrumentRepository: InstrumentRepository,
) {
    // 그 종목 첫 봉부터 until까지 수정 일봉으로 시계열을 만든다. 시작 봉이 다르면 EMA와 OBV 값이 달라져서
    // 일일 발표, 백테스트, 차트가 모두 이 함수를 같은 범위로 부르고 날짜별 점수는 TaScoreCalculator.score로 뽑는다
    fun series(symbol: String, until: LocalDate): IndicatorSeries? {
        val rows = stockDailyRepository.findBySymbolAndSessionDateLessThanEqualOrderBySessionDate(symbol, until)
        if (rows.isEmpty()) return null
        return IndicatorSeries(rows.map { Bar.of(it) })
    }

    // 기준일과 같은 날 CNN 값. 없으면 시장 심리 범주를 폭 하나로 낸다
    fun fearGreed(base: LocalDate): Double? {
        val row = macroDailyRepository.findFirstBySeriesAndObsDateLessThanEqualOrderByObsDateDesc(MacroSeries.CNN_FEAR_GREED, base)
        if (row == null || row.obsDate != base) return null
        return row.value
    }

    // S&P 500 현재 구성 개별주 중 기준일 종가가 SMA50 위인 비율과 센 종목 수. 기준일까지 50거래일 봉이 다 있는 종목만 센다
    fun breadth(base: LocalDate, calendar: SessionCalendar): Breadth {
        val members = instrumentRepository.findAll()
            .filter { it.inSp500 && it.symbolGroup == SymbolGroup.STOCK }
            .map { it.symbol }
        if (members.isEmpty()) return Breadth(null, 0, 0)
        var from = base
        repeat(BREADTH_DAYS - 1) { from = calendar.prev(from) ?: from }
        val closes = stockDailyRepository.findBySymbolInAndSessionDateBetween(members, from, base)
            .groupBy { it.symbol }
            .values
            .map { bars -> bars.sortedBy { it.sessionDate }.map { it.closeAdj } }
        return MarketBreadthCalculator.aboveSma50(closes, MIN_BREADTH_SAMPLE)
    }

    private companion object {
        const val BREADTH_DAYS = 50

        // 잠정값이라 calib-v2를 잴 때 다시 정한다
        const val MIN_BREADTH_SAMPLE = 400
    }
}
