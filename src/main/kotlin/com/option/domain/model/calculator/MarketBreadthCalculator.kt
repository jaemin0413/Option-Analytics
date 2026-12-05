package com.option.domain.model.calculator

// counted는 50봉이 다 있어 계산된 종목 수, above는 그중 SMA50 위인 종목 수
data class Breadth(val percentAboveSma50: Double?, val counted: Int, val above: Int)

// 시장 폭
object MarketBreadthCalculator {
    private const val WINDOW = 50

    // 종가는 오래된 것부터. 50개가 안 되는 종목은 세지 않고, 종가가 SMA50보다 클 때만 위로 센다
    fun aboveSma50(closesBySymbol: Collection<List<Double>>, minSample: Int): Breadth {
        val usable = closesBySymbol.filter { it.size >= WINDOW }
        val above = usable.count { it.last() > it.takeLast(WINDOW).average() }
        val percent = if (usable.size < minSample || usable.isEmpty()) null else above * 100.0 / usable.size
        return Breadth(percent, usable.size, above)
    }
}
