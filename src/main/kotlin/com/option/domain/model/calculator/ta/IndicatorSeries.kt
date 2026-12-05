package com.option.domain.model.calculator.ta

import com.option.domain.market.entity.StockDaily
import com.option.domain.model.calculator.RealizedVolCalculator
import java.time.LocalDate
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sign
import kotlin.math.sqrt

// 수정 일봉. 시가, 고가, 저가, VWAP은 수정 비율을 곱했고 거래량은 분할만 반영한 값이다
data class Bar(
    val date: LocalDate,
    val open: Double,
    val high: Double,
    val low: Double,
    val close: Double,
    // 빈 봉이 하나라도 있으면 그 종목의 거래량 지표는 모두 결측이다
    val volume: Double?,
    // 엔진은 일봉 VWAP을 쓰지 않는다. VWAP 20은 대표가격으로 계산한다
    val vwap: Double?,
) {
    companion object {
        // stock_daily 한 행을 수정 일봉으로 바꾼다. 종가는 close_adj, 시가와 고가와 저가와 VWAP은 close_adj/close_raw를 곱한다
        // 거래량은 분할만 반영한 volume_adj다. 배당이 섞인 수정 비율로 나누면 틀린다
        fun of(row: StockDaily): Bar {
            val ratio = row.closeAdj / row.closeRaw
            return Bar(
                date = row.sessionDate,
                open = row.openPrice * ratio,
                high = row.highPrice * ratio,
                low = row.lowPrice * ratio,
                close = row.closeAdj,
                volume = row.volumeAdj?.toDouble(),
                vwap = row.vwap?.times(ratio),
            )
        }
    }
}

// 일봉 지표 시계열. 선마다 봉 배열과 길이가 같고 i번째 값은 0..i번째 봉만 쓴다.
// 종목마다 한 번 만들고 날짜별 투표는 TaScoreCalculator가 인덱스로 뽑는다
class IndicatorSeries(val bars: List<Bar>) {
    init {
        require(bars.isNotEmpty()) { "봉이 하나도 없다" }
    }

    private val n = bars.size
    private val close = bars.map { it.close }

    // OBV가 누적값이라 거래량이 빈 봉이 하나라도 있으면 종목 통째로 거래량 지표를 결측으로 둔다
    private val volumeKnown = bars.all { it.volume != null }
    private val volume = bars.map { it.volume ?: 0.0 }

    val ma20 = sma(close, 20)
    val ma50 = sma(close, 50)
    val ma200 = sma(close, 200)
    val rsi = wilderRsi(close)

    private val ema12 = ema(close, 12)
    private val ema26 = ema(close, 26)
    val macdLine: List<Double?> = ema26.mapIndexed { i, slow -> if (slow == null) null else ema12[i]!! - slow }
    val macdSignal = padded(25, ema(macdLine.drop(25).filterNotNull(), 9))
    val macdHistogram: List<Double?> = macdLine.mapIndexed { i, line ->
        val signal = macdSignal[i]
        if (line == null || signal == null) null else line - signal
    }

    // Wilder 평활 결과의 k번째 값은 k+1번째 봉 자리다
    private val trueRange = (1 until n).map { i ->
        maxOf(bars[i].high - bars[i].low, abs(bars[i].high - close[i - 1]), abs(bars[i].low - close[i - 1]))
    }
    private val smoothedRange = wilder(trueRange, 14)
    val atr = padded(1, smoothedRange)

    private val upMove = (1 until n).map { i ->
        val up = bars[i].high - bars[i - 1].high
        val down = bars[i - 1].low - bars[i].low
        if (up > down) max(0.0, up) else 0.0
    }
    private val downMove = (1 until n).map { i ->
        val up = bars[i].high - bars[i - 1].high
        val down = bars[i - 1].low - bars[i].low
        if (down > up) max(0.0, down) else 0.0
    }
    val plusDi = directional(wilder(upMove, 14))
    val minusDi = directional(wilder(downMove, 14))
    private val dx = (14 until n).map { i ->
        val plus = plusDi[i] ?: 0.0
        val minus = minusDi[i] ?: 0.0
        if (plus == 0.0 && minus == 0.0) 0.0 else 100 * abs(plus - minus) / (plus + minus)
    }
    val adx = padded(14, wilder(dx, 14))

    val stochK: List<Double?> = bars.indices.map { i ->
        if (i < 13) {
            null
        } else {
            val low = lowest(i - 13, i)
            val high = highest(i - 13, i)
            if (high == low) 50.0 else 100 * (close[i] - low) / (high - low)
        }
    }
    val stochD = padded(13, sma(stochK.drop(13).filterNotNull(), 3))
    val roc: List<Double?> = close.indices.map { i -> if (i < 20) null else (close[i] / close[i - 20] - 1) * 100 }

    // 볼린저 표준편차는 모집단, 20으로 나눈다
    private val deviation: List<Double?> = ma20.mapIndexed { i, mid ->
        if (mid == null) {
            null
        } else {
            var squares = 0.0
            for (j in i - 19..i) {
                val d = close[j] - mid
                squares += d * d
            }
            sqrt(squares / 20)
        }
    }
    val bbUpper: List<Double?> = ma20.mapIndexed { i, mid -> if (mid == null) null else mid + 2 * deviation[i]!! }
    val bbLower: List<Double?> = ma20.mapIndexed { i, mid -> if (mid == null) null else mid - 2 * deviation[i]!! }
    val bbWidth: List<Double?> = ma20.mapIndexed { i, mid -> if (mid == null) null else (bbUpper[i]!! - bbLower[i]!!) / mid }
    val bbPercent: List<Double?> = bars.indices.map { i ->
        val upper = bbUpper[i]
        val lower = bbLower[i]
        when {
            upper == null || lower == null -> null
            upper == lower -> 0.5
            else -> (close[i] - lower) / (upper - lower)
        }
    }

    private val onBalance = onBalanceVolume()
    val obv = volumeOnly(onBalance)
    val obvMa = volumeOnly(sma(onBalance, 20))
    val vr = volumeOnly(bars.indices.map { i -> if (i < 20) null else volumeRatio(i) })
    val cmf = volumeOnly(bars.indices.map { i -> if (i < 19) null else moneyFlow(i) })
    val relativeVolume = volumeOnly(bars.indices.map { i -> if (i < 20) null else relativeVolumeAt(i) })
    // 직전 20봉 평균 거래량. 차트의 상대거래량 기준선이고 목업 calculate에는 없어서 byName에 넣지 않는다
    val volumeMa = volumeOnly(bars.indices.map { i -> if (i < 20) null else volumeSum(i - 20, i - 1) / 20 })
    // 일봉 VWAP은 쓰지 않고 대표가격 고가+저가+종가 나누기 3을 거래량으로 가중한다
    val vwap = volumeOnly(bars.indices.map { i -> if (i < 19) null else vwap20(i) })
    val mfi = volumeOnly(bars.indices.map { i -> if (i < 14) null else moneyFlowIndex(i) })
    // RV는 표본 표준편차, 19로 나눈 일간 값을 연율화한다
    val rv: List<Double?> = bars.indices.map { i ->
        if (i < 20) null else RealizedVolCalculator.dailyStdev(close.subList(i - 20, i + 1))!! * sqrt(252.0) * 100
    }

    val donHigh: List<Double?> = bars.indices.map { i -> if (i < 20) null else highest(i - 20, i - 1) }
    val donLow: List<Double?> = bars.indices.map { i -> if (i < 20) null else lowest(i - 20, i - 1) }
    val high52: List<Double?> = bars.indices.map { i -> if (i < 252) null else highest(i - 252, i - 1) }
    val low52: List<Double?> = bars.indices.map { i -> if (i < 252) null else lowest(i - 252, i - 1) }

    val tenkan: List<Double?> = bars.indices.map { i -> if (i < 8) null else midRange(i - 8, i) }
    val kijun: List<Double?> = bars.indices.map { i -> if (i < 25) null else midRange(i - 25, i) }
    val spanA: List<Double?> = (0 until n).map { spanAAt(it) }
    val spanB: List<Double?> = (0 until n).map { spanBAt(it) }
    // 마지막 봉 뒤 26칸. 날짜는 호출자가 거래일 달력으로 붙인다
    val futureSpanA: List<Double?> = (n until n + 26).map { spanAAt(it) }
    val futureSpanB: List<Double?> = (n until n + 26).map { spanBAt(it) }

    val support: List<Double?> = bars.indices.map { swingSupport(it) }
    val resistance: List<Double?> = bars.indices.map { swingResistance(it) }

    // 차트 응답과 테스트가 이름으로 훑을 때 쓴다. 이름은 목업 calculate 결과와 같다
    fun byName(): Map<String, List<Double?>> = linkedMapOf(
        "ma20" to ma20, "ma50" to ma50, "ma200" to ma200, "rsi" to rsi,
        "macdLine" to macdLine, "macdSignal" to macdSignal, "macdHistogram" to macdHistogram,
        "plus" to plusDi, "minus" to minusDi, "adx" to adx, "atr" to atr, "stochK" to stochK, "stochD" to stochD,
        "roc" to roc, "bbUpper" to bbUpper, "bbLower" to bbLower, "bbWidth" to bbWidth, "bbPercent" to bbPercent,
        "obv" to obv, "obvMa" to obvMa, "vr" to vr, "cmf" to cmf, "relativeVolume" to relativeVolume,
        "vwap" to vwap, "mfi" to mfi, "rv" to rv, "donHigh" to donHigh, "donLow" to donLow,
        "high52" to high52, "low52" to low52, "tenkan" to tenkan, "kijun" to kijun,
        "spanA" to spanA, "spanB" to spanB, "support" to support, "resistance" to resistance,
    )

    private fun padded(count: Int, values: List<Double?>): List<Double?> = (List(count) { null } + values).take(n)

    private fun volumeOnly(values: List<Double?>): List<Double?> = if (volumeKnown) values else List(n) { null }

    private fun directional(smoothed: List<Double?>): List<Double?> = padded(1, smoothed.mapIndexed { k, move ->
        val range = smoothedRange[k]
        if (move == null || range == null || range == 0.0) null else 100 * move / range
    })

    private fun highest(from: Int, to: Int): Double {
        var result = bars[from].high
        for (j in from + 1..to) result = max(result, bars[j].high)
        return result
    }

    private fun lowest(from: Int, to: Int): Double {
        var result = bars[from].low
        for (j in from + 1..to) result = min(result, bars[j].low)
        return result
    }

    private fun midRange(from: Int, to: Int): Double = (highest(from, to) + lowest(from, to)) / 2

    private fun volumeSum(from: Int, to: Int): Double {
        var sum = 0.0
        for (j in from..to) sum += volume[j]
        return sum
    }

    private fun typicalPrice(bar: Bar): Double = (bar.high + bar.low + bar.close) / 3

    private fun onBalanceVolume(): List<Double> {
        val result = ArrayList<Double>(n)
        result.add(0.0)
        for (i in 1 until n) result.add(result[i - 1] + sign(close[i] - close[i - 1]) * volume[i])
        return result
    }

    // 오른 날 거래량과 내린 날 거래량의 비, 보합은 반씩 나눈다
    private fun volumeRatio(i: Int): Double? {
        var up = 0.0
        var down = 0.0
        var flat = 0.0
        for (j in i - 19..i) {
            if (close[j] > close[j - 1]) {
                up += volume[j]
            } else if (close[j] < close[j - 1]) {
                down += volume[j]
            } else {
                flat += volume[j]
            }
        }
        val below = down + flat / 2
        return if (below == 0.0) null else 100 * (up + flat / 2) / below
    }

    private fun moneyFlow(i: Int): Double? {
        val total = volumeSum(i - 19, i)
        if (total == 0.0) return null
        var flow = 0.0
        for (j in i - 19..i) {
            val bar = bars[j]
            val multiplier = if (bar.high == bar.low) 0.0 else (2 * bar.close - bar.high - bar.low) / (bar.high - bar.low)
            flow += multiplier * volume[j]
        }
        return flow / total
    }

    private fun relativeVolumeAt(i: Int): Double? {
        val average = volumeSum(i - 20, i - 1) / 20
        // 직전 20봉 거래량이 모두 0이면 나눌 수 없어 결측
        return if (average == 0.0) null else volume[i] / average
    }

    private fun vwap20(i: Int): Double? {
        val total = volumeSum(i - 19, i)
        if (total == 0.0) return null
        var sum = 0.0
        for (j in i - 19..i) sum += typicalPrice(bars[j]) * volume[j]
        return sum / total
    }

    private fun moneyFlowIndex(i: Int): Double {
        var positive = 0.0
        var negative = 0.0
        for (j in i - 13..i) {
            val typical = typicalPrice(bars[j])
            val prior = typicalPrice(bars[j - 1])
            if (typical > prior) {
                positive += typical * volume[j]
            } else if (typical < prior) {
                negative += typical * volume[j]
            }
        }
        if (negative == 0.0) return if (positive == 0.0) 50.0 else 100.0
        return 100 - 100 / (1 + positive / negative)
    }

    // 선행 스팬은 26봉 전에 계산한 값을 t 자리에 둔다
    private fun spanAAt(t: Int): Double? {
        if (t < 51) return null
        return (tenkan[t - 26]!! + kijun[t - 26]!!) / 2
    }

    private fun spanBAt(t: Int): Double? = if (t < 77) null else midRange(t - 77, t - 26)

    // 좌우 2봉으로 확정된 피벗만 본다. 오른쪽 2봉이 i를 넘지 않는다
    private fun swingSupport(i: Int): Double? {
        var result: Double? = null
        for (j in max(2, i - 60) until max(2, i - 1)) {
            val low = bars[j].low
            val pivot = listOf(j - 2, j - 1, j + 1, j + 2).all { low <= bars[it].low }
            if (pivot && low <= close[i] && (result == null || low > result)) result = low
        }
        return result
    }

    private fun swingResistance(i: Int): Double? {
        var result: Double? = null
        for (j in max(2, i - 60) until max(2, i - 1)) {
            val high = bars[j].high
            val pivot = listOf(j - 2, j - 1, j + 1, j + 2).all { high >= bars[it].high }
            if (pivot && high >= close[i] && (result == null || high < result)) result = high
        }
        return result
    }
}

fun sma(values: List<Double>, period: Int): List<Double?> = values.indices.map { i ->
    if (i < period - 1) null else values.subList(i - period + 1, i + 1).sum() / period
}

// 첫 값은 앞 period개 평균으로 시작한다
fun ema(values: List<Double>, period: Int): List<Double?> {
    val result = ArrayList<Double?>(values.size)
    var previous: Double? = null
    for (i in values.indices) {
        if (i < period - 1) {
            result.add(null)
            continue
        }
        val next = if (previous == null) {
            values.subList(0, period).sum() / period
        } else {
            values[i] * 2 / (period + 1) + previous * (1 - 2.0 / (period + 1))
        }
        result.add(next)
        previous = next
    }
    return result
}

fun wilderRsi(values: List<Double>, period: Int = 14): List<Double?> {
    val gain = wilder(values.zipWithNext { a, b -> max(0.0, b - a) }, period)
    val loss = wilder(values.zipWithNext { a, b -> max(0.0, a - b) }, period)
    val rsi = gain.mapIndexed { i, g ->
        val l = loss[i]
        when {
            g == null || l == null -> null
            l == 0.0 -> if (g == 0.0) 50.0 else 100.0
            else -> 100 - 100 / (1 + g / l)
        }
    }
    return (listOf(null) + rsi).take(values.size)
}

// Wilder 평활. 첫 값은 앞 period개 평균이다
private fun wilder(values: List<Double>, period: Int): List<Double?> {
    val result = ArrayList<Double?>(values.size)
    var previous: Double? = null
    for (i in values.indices) {
        if (i < period - 1) {
            result.add(null)
            continue
        }
        val next = if (previous == null) {
            values.subList(0, period).sum() / period
        } else {
            (previous * (period - 1) + values[i]) / period
        }
        result.add(next)
        previous = next
    }
    return result
}
