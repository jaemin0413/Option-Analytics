package com.option.domain.model.calculator.ta

import com.option.domain.market.util.SessionCalendar
import java.time.LocalDate
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

// 봉 밖에서 들어오는 값. null이면 그 지표는 결측이다
data class OutsideInputs(
    val maxPain: Double? = null,
    // 주간 1σ, 가격 단위
    val weeklySigma: Double? = null,
    // 직전 발표의 풋벽과 콜벽. 직전 벽과 만기나 가격 단위가 다른 날은 호출자가 null로 넘긴다
    val putWall: Double? = null,
    val callWall: Double? = null,
    val gexPositive: Boolean? = null,
    // 거래량 PCR의 직전 252일 백분위, 0~100
    val pcrPercentile: Double? = null,
    val ivRank: Double? = null,
    // 같은 날 CNN 공포 탐욕 지수
    val fearGreed: Double? = null,
    // S&P 500 구성 개별주 중 SMA50 위 비율, 0~100. 표본이 모자란 날은 null
    val breadthPercent: Double? = null,
    // 기준일 다음 거래일부터 5거래일 안에 FOMC, CPI, 고용 발표가 있나
    val macroEventAhead: Boolean = false,
    // 같은 창에 자기 실적이 있나. 개별주일 때만 true로 넘긴다
    val earningsAhead: Boolean = false,
)

enum class Grade { REFERENCE, STRONG_DOWN, DOWN, NEUTRAL, UP, STRONG_UP }

data class TaSummary(
    val raw: Double,
    val factor: Double,
    val score: Double,
    val grade: Grade,
    val valid: Int,
    val up: Int,
    val neutral: Int,
    val down: Int,
    val split: Boolean,
)

// values, extras, votes의 키는 TaRules.INDICATORS, categories의 키는 TaRules.CATEGORIES와 같다
data class TaResult(
    val values: Map<String, Double?>,
    val extras: Map<String, Double?>,
    val votes: Map<String, Double?>,
    val categories: Map<String, Double?>,
    val summary: TaSummary,
)

// 지표 투표를 범주 8개로 모아 점수와 등급을 낸다. 일일 발표, 백테스트, 차트가 모두 이 함수를 부른다
object TaScoreCalculator {
    private const val SIDE = 6.0
    private const val STRONG = 16.9
    private const val MIN_VALID = 6
    private const val EVENT_WINDOW = 5

    fun score(series: IndicatorSeries, index: Int, inputs: OutsideInputs): TaResult {
        val votes = indicatorVotes(series, index, inputs)
        val categories = categoryValues(votes.votes)
        val summary = aggregate(categories, inputs.macroEventAhead, inputs.earningsAhead)
        return TaResult(votes.values, votes.extras, votes.votes, categories, summary)
    }

    // OBV와 VR은 먼저 둘을 평균해 한 표로 세고, 표시만 하는 지표와 결측은 뺀다
    fun categoryValues(votes: Map<String, Double?>): Map<String, Double?> {
        val result = LinkedHashMap<String, Double?>()
        for (category in TaRules.CATEGORIES) {
            val groups = LinkedHashMap<String, MutableList<Double>>()
            for ((id, vote) in votes) {
                if (vote == null || id in TaRules.DISPLAY_ONLY || TaRules.CATEGORY_OF[id] != category) continue
                val group = if (id == "obv" || id == "vr") "obv+vr" else id
                groups.getOrPut(group) { mutableListOf() }.add(vote)
            }
            result[category] = if (groups.isEmpty()) null else groups.values.map { it.average() }.average()
        }
        return result
    }

    // 원점수는 결측이 아닌 범주 값 평균 ×100이고, 값이 0인 범주도 평균에 넣는다
    fun aggregate(categories: Map<String, Double?>, macroEventAhead: Boolean, earningsAhead: Boolean): TaSummary {
        val values = categories.values.filterNotNull()
        val valid = values.size
        val raw = if (values.isEmpty()) 0.0 else values.average() * 100
        val factor = eventFactor(macroEventAhead, earningsAhead)
        val score = raw * factor
        val up = values.count { it > 0 }
        val down = values.count { it < 0 }
        val sameSide = if (score >= 0) up else down
        return TaSummary(raw, factor, score, grade(score, sameSide, valid), valid, up, valid - up - down, down, up >= 2 && down >= 2)
    }

    // 반올림 전 점수로 판정한다
    fun grade(score: Double, sameSide: Int, valid: Int): Grade {
        if (valid < MIN_VALID) return Grade.REFERENCE
        val strong = abs(score) >= STRONG && sameSide >= valid / 2 + 1
        return when {
            score >= SIDE -> if (strong) Grade.STRONG_UP else Grade.UP
            score <= -SIDE -> if (strong) Grade.STRONG_DOWN else Grade.DOWN
            else -> Grade.NEUTRAL
        }
    }

    // 거시 일정은 여러 개여도 한 번만 곱하고, 실적은 그 위에 더 곱한다. 방향은 바꾸지 않는다
    fun eventFactor(macroEventAhead: Boolean, earningsAhead: Boolean): Double {
        val macro = if (macroEventAhead) 0.8 else 1.0
        val earnings = if (earningsAhead) 0.5 else 1.0
        return macro * earnings
    }

    // 기준일 다음 거래일부터 5거래일. 기준일 당일과 지난 일정은 들어가지 않는다
    fun eventWindow(calendar: SessionCalendar, base: LocalDate): List<LocalDate> {
        val days = mutableListOf<LocalDate>()
        var day = base
        while (days.size < EVENT_WINDOW) {
            val next = calendar.next(day) ?: break
            days.add(next)
            day = next
        }
        return days
    }

    fun vrVote(value: Double?): Double? = when {
        value == null -> null
        value <= 70 -> 1.0
        value >= 450 -> -1.0
        value >= 300 -> -0.5
        else -> 0.0
    }

    fun sentimentVote(value: Double): Double = when {
        value <= 15 -> 1.0
        value < 25 -> 0.5
        value >= 85 -> -1.0
        value > 75 -> -0.5
        else -> 0.0
    }

    // 벽은 직전 발표 값이다. 받침과 천장 표는 GEX가 양수이고 종가가 벽 사이에 있을 때만 준다
    fun wallVote(close: Double, put: Double, call: Double, sigma: Double, gexPositive: Boolean): Double {
        if (close > call * 1.005) return 1.0
        if (close < put * 0.995) return -1.0
        if (!gexPositive || close < put || close > call) return 0.0
        val nearPut = close - put <= sigma / 4
        val nearCall = call - close <= sigma / 4
        return when {
            nearPut == nearCall -> 0.0
            nearPut -> 0.5
            else -> -0.5
        }
    }

    private class IndicatorVotes {
        val values = LinkedHashMap<String, Double?>()
        val extras = LinkedHashMap<String, Double?>()
        val votes = LinkedHashMap<String, Double?>()

        fun add(id: String, value: Double?, vote: Double?, extra: Double? = null) {
            values[id] = value
            extras[id] = extra
            votes[id] = if (value == null || id in TaRules.DISPLAY_ONLY) null else vote
        }
    }

    private fun indicatorVotes(s: IndicatorSeries, i: Int, inputs: OutsideInputs): IndicatorVotes {
        val result = IndicatorVotes()
        val close = s.bars[i].close

        // 추세
        val ma20 = s.ma20[i]
        val ma50 = s.ma50[i]
        val ma200 = s.ma200[i]
        val maVote = when {
            ma20 == null || ma50 == null || ma200 == null -> null
            close > ma20 && ma20 > ma50 && ma50 > ma200 -> 1.0
            close < ma20 && ma20 < ma50 && ma50 < ma200 -> -1.0
            else -> 0.0
        }
        result.add("ma", ma20, maVote, ma200)

        val macd = s.macdLine[i]
        val signal = s.macdSignal[i]
        val macdVote = when {
            macd == null || signal == null -> null
            macd > signal && macd > 0 -> 1.0
            macd < signal && macd < 0 -> -1.0
            else -> signHalf(macd - signal)
        }
        result.add("macd", macd, macdVote, signal)

        val adx = s.adx[i]
        val plus = s.plusDi[i]
        val minus = s.minusDi[i]
        val adxVote = when {
            adx == null -> null
            adx < 25 -> 0.0
            // 목업처럼 +DI가 클 때만 +1이고, 같거나 DI가 없으면 −1
            plus != null && minus != null && plus > minus -> 1.0
            else -> -1.0
        }
        result.add("adx", adx, adxVote)

        val donHigh = s.donHigh[i]
        val donLow = s.donLow[i]
        val donchianVote = when {
            donHigh == null || donLow == null -> null
            close > donHigh -> 1.0
            close < donLow -> -1.0
            else -> 0.0
        }
        result.add("donchian", donHigh, donchianVote, donLow)

        val spanA = s.spanA[i]
        val spanB = s.spanB[i]
        val tenkan = s.tenkan[i]
        val kijun = s.kijun[i]
        val ichimokuVote = when {
            spanA == null || spanB == null || tenkan == null || kijun == null -> null
            close > max(spanA, spanB) && tenkan > kijun -> 1.0
            close < min(spanA, spanB) && tenkan < kijun -> -1.0
            else -> 0.0
        }
        result.add("ichimoku", spanA, ichimokuVote, spanB)

        // 모멘텀
        val rsi = s.rsi[i]
        result.add("rsi", rsi, if (rsi == null) null else oscillatorVote(rsi, 30.0, 70.0))
        val stochK = s.stochK[i]
        result.add("stochastic", stochK, if (stochK == null) null else oscillatorVote(stochK, 20.0, 80.0), s.stochD[i])
        val roc = s.roc[i]
        result.add("roc", roc, if (roc == null) null else signHalf(roc))

        // 변동성
        val percentB = s.bbPercent[i]
        result.add("bollinger", percentB, if (percentB == null) null else oscillatorVote(percentB, 0.0, 1.0))
        result.add("squeeze", s.bbWidth[i], squeezeVote(s, i, close), squeezeCut(s, i))
        result.add("atr", s.atr[i], null)
        result.add("rv", s.rv[i], null)

        // 거래량
        val obv = s.obv[i]
        val obvMa = s.obvMa[i]
        result.add("obv", obv, if (obv == null || obvMa == null) null else signHalf(obv - obvMa))
        val vr = s.vr[i]
        result.add("vr", vr, vrVote(vr))
        val cmf = s.cmf[i]
        val cmfVote = when {
            cmf == null -> null
            cmf >= 0.05 -> 0.5
            cmf <= -0.05 -> -0.5
            else -> 0.0
        }
        result.add("cmf", cmf, cmfVote)
        val relativeVolume = s.relativeVolume[i]
        val relativeVolumeVote = when {
            relativeVolume == null -> null
            relativeVolume >= 1.5 -> signHalf(close - s.bars[i - 1].close)
            else -> 0.0
        }
        result.add("relativeVolume", relativeVolume, relativeVolumeVote)
        val vwap = s.vwap[i]
        result.add("vwap", vwap, if (vwap == null) null else signHalf(close - vwap))
        val mfi = s.mfi[i]
        result.add("mfi", mfi, if (mfi == null) null else oscillatorVote(mfi, 20.0, 80.0))

        // 지지와 저항
        val high52 = s.high52[i]
        val low52 = s.low52[i]
        val highLowVote = when {
            high52 == null || low52 == null -> null
            close > high52 -> 1.0
            close < low52 -> -1.0
            else -> 0.0
        }
        result.add("highlow", high52, highLowVote, low52)

        val support = s.support[i]
        val resistance = s.resistance[i]
        result.add("swing", support ?: resistance, swingVote(close, support, resistance, s.atr[i]), resistance)

        // 옵션 포지션
        val pain = inputs.maxPain
        val sigma = inputs.weeklySigma
        if (pain != null && sigma != null) {
            val painVote = if (abs(pain - close) >= sigma * 0.25) signHalf(pain - close) else 0.0
            result.add("maxpain", pain, painVote)
        } else {
            result.add("maxpain", null, null)
        }

        val put = inputs.putWall
        val call = inputs.callWall
        val gexPositive = inputs.gexPositive
        if (put != null && call != null && sigma != null && gexPositive != null) {
            result.add("walls", put, wallVote(close, put, call, sigma, gexPositive), call)
        } else {
            result.add("walls", null, null)
        }

        // 옵션 심리
        val pcr = inputs.pcrPercentile
        val pcrVote = when {
            pcr == null -> null
            pcr >= 90 -> 0.5
            pcr <= 10 -> -0.5
            else -> 0.0
        }
        result.add("pcr", pcr, pcrVote)
        result.add("iv", inputs.ivRank, null)

        // 시장 심리. CNN이 빠진 날은 폭 하나로 범주 값을 낸다
        val fearGreed = inputs.fearGreed
        result.add("sentiment", fearGreed, if (fearGreed == null) null else sentimentVote(fearGreed))
        val breadth = inputs.breadthPercent
        val breadthVote = when {
            breadth == null -> null
            breadth >= 60 -> 0.5
            breadth <= 40 -> -0.5
            else -> 0.0
        }
        result.add("breadth", breadth, breadthVote)
        return result
    }

    // 직전 120봉 밴드폭의 하위 20% 경계. 봉이 모자라면 null
    private fun squeezeCut(s: IndicatorSeries, i: Int): Double? {
        if (i + 1 < 140) return null
        val recent = s.bbWidth.subList(max(0, i - 120), i).filterNotNull().sorted()
        if (recent.size < 100) return null
        return recent[(recent.size * 0.2).toInt()]
    }

    // 직전 20봉에 밴드폭이 직전 120봉 하위 20%까지 좁아진 봉이 있고 오늘 밴드를 뚫으면 그 방향
    private fun squeezeVote(s: IndicatorSeries, i: Int, close: Double): Double? {
        if (i + 1 < 140) return null
        val cut = squeezeCut(s, i) ?: return 0.0
        val squeezed = s.bbWidth.subList(i - 20, i).any { it != null && it <= cut }
        val upper = s.bbUpper[i]
        val lower = s.bbLower[i]
        return when {
            !squeezed || upper == null || lower == null -> 0.0
            close > upper -> 1.0
            close < lower -> -1.0
            else -> 0.0
        }
    }

    // 0.5 ATR 안에 지지만 있으면 +½, 저항만 있으면 −½, 둘 다거나 둘 다 아니면 0
    private fun swingVote(close: Double, support: Double?, resistance: Double?, atr: Double?): Double? {
        // ATR이 생기는 15봉 전에는 거리를 잴 수 없어 결측
        if (atr == null) return null
        if (support == null && resistance == null) return null
        val nearSupport = support != null && close - support <= atr * 0.5
        val nearResistance = resistance != null && resistance - close <= atr * 0.5
        return when {
            nearSupport == nearResistance -> 0.0
            nearSupport -> 0.5
            else -> -0.5
        }
    }

    // 과매도 쪽 끝이면 +1, 과매수 쪽 끝이면 −1
    private fun oscillatorVote(value: Double, oversold: Double, overbought: Double): Double = when {
        value <= oversold -> 1.0
        value >= overbought -> -1.0
        else -> 0.0
    }

    private fun signHalf(value: Double): Double = when {
        value > 0 -> 0.5
        value < 0 -> -0.5
        else -> 0.0
    }
}
