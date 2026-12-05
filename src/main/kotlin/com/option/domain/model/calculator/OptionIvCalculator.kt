package com.option.domain.model.calculator

import com.option.domain.market.vo.OptionType
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlin.math.abs
import kotlin.math.sqrt

data class IvSummary(val iv30: Double?, val iv60: Double?, val skew30: Double?, val termStructure: Double?)

// 옵션 IV 요약. 30일과 60일 ATM IV, 스큐, 기간구조를 낸다
object OptionIvCalculator {
    private const val YEAR_DAYS = 365.0
    private const val SKEW_DELTA = 0.25
    private const val DELTA_TOLERANCE = 0.05

    // 만기까지 일수는 달력일이다. ATM 대신 위아래 행사가의 값을 쓴 경우도 유효로 본다.
    fun summarize(rows: List<OptionRow>, spot: Double, base: LocalDate): IvSummary {
        val byExpiry = rows.groupBy { it.expiry }.filterKeys { it.isAfter(base) }
        val iv30 = interpolated(byExpiry, base, 30) { ExpectedMoveCalculator.atmIv(it, spot)?.iv }
        val iv60 = interpolated(byExpiry, base, 60) { ExpectedMoveCalculator.atmIv(it, spot)?.iv }
        val put30 = interpolated(byExpiry, base, 30) { closestIv(it, OptionType.PUT) }
        val call30 = interpolated(byExpiry, base, 30) { closestIv(it, OptionType.CALL) }
        val skew30 = if (put30 == null || call30 == null) null else put30 - call30
        val term = if (iv30 == null || iv60 == null) null else iv30 / iv60
        return IvSummary(iv30, iv60, skew30, term)
    }

    // 목표 일수를 사이에 둔 두 만기의 값을 총분산으로 선형 보간하고 다시 iv로 바꾼다. 총분산은 iv의 제곱에 일수를 곱한 값이다.
    // 두 만기 중 하나라도 값이 없으면 null이다.
    private fun interpolated(
        byExpiry: Map<LocalDate, List<OptionRow>>,
        base: LocalDate,
        target: Int,
        ivOf: (List<OptionRow>) -> Double?,
    ): Double? {
        val low = byExpiry.keys.filter { days(base, it) <= target }.maxOrNull() ?: return null
        val high = byExpiry.keys.filter { days(base, it) >= target }.minOrNull() ?: return null
        val lowIv = ivOf(byExpiry.getValue(low)) ?: return null
        val highIv = ivOf(byExpiry.getValue(high)) ?: return null
        val lowDays = days(base, low)
        val highDays = days(base, high)
        val lowVar = lowIv * lowIv * lowDays
        val highVar = highIv * highIv * highDays
        val total = if (lowDays == highDays) lowVar else lowVar + (highVar - lowVar) * (target - lowDays) / (highDays - lowDays)
        return sqrt(total / target)
    }

    // 25델타에 가장 가까운 행의 IV. 오차는 0.05까지 본다
    private fun closestIv(rows: List<OptionRow>, type: OptionType): Double? {
        val sign = if (type == OptionType.PUT) -1 else 1
        val best = rows
            .filter { it.type == type && it.iv != null && it.delta != null }
            .minByOrNull { abs(it.delta!! - sign * SKEW_DELTA) } ?: return null
        return if (abs(best.delta!! - sign * SKEW_DELTA) <= DELTA_TOLERANCE) best.iv else null
    }

    private fun days(base: LocalDate, expiry: LocalDate): Int = ChronoUnit.DAYS.between(base, expiry).toInt()
}
