package com.option.domain.model.calculator

import java.time.LocalDate

enum class RiskLevel { LOW, NORMAL, HIGH, VERY_HIGH }

data class RiskInput(
    val vix: Double?,
    val vixTerm: Double?, // VIX / VIX3M
    val vvix: Double?,
    val hyLevel: Double?, // bp
    val hyChange: Double?, // bp, 20거래일 변화
)

data class RiskResult(
    val stages: Map<String, Int?>,
    val volatility: Double?,
    val credit: Double?,
    val score: Double?,
    val level: RiskLevel?, // null이면 자료 없음
    val version: String,
)

// 위험도
object RiskCalculator {
    const val VERSION = "risk-v1"

    // 발표 때 만드는 위험도 지표 id와 순서. 위험도 행이 없는 날의 자료 없음 줄도 이 목록을 쓴다
    val SCORED_IDS = listOf("vix", "term", "vvix", "hyLevel", "hyChange")
    val REFERENCE_IDS = listOf("ccc", "ig", "skew", "vix9d", "t10y3m", "t10y2y", "nfci", "stlfsi", "dollar", "pcr")
    val OVERALL_CUTS = listOf(0.75, 1.5, 2.25)
    private val VIX = listOf(17.6, 22.7, 28.5)
    private val TERM = listOf(0.89, 0.95, 1.0)
    private val VVIX = listOf(91.0, 102.0, 115.0)
    private val HY_LEVEL = listOf(300.0, 400.0, 500.0)
    private val HY_CHANGE = listOf(-3.0, 13.0, 33.0)
    private const val CHANGE_DAYS = 28L

    // 경계값과 같으면 한 단계 위
    fun stage(value: Double, cuts: List<Double>): Int = cuts.count { value >= it }

    private fun stageOrNull(value: Double?, cuts: List<Double>): Int? = if (value == null) null else stage(value, cuts)

    // 종합 점수와 묶음 점수는 같은 경계로 단계를 낸다. 점수가 없으면 자료 없음
    fun level(score: Double?): RiskLevel? = if (score == null) null else RiskLevel.entries[stage(score, OVERALL_CUTS)]

    fun calculate(input: RiskInput): RiskResult {
        val stages = linkedMapOf(
            "vix" to stageOrNull(input.vix, VIX),
            "term" to stageOrNull(input.vixTerm, TERM),
            "vvix" to stageOrNull(input.vvix, VVIX),
            "hyLevel" to stageOrNull(input.hyLevel, HY_LEVEL),
            "hyChange" to stageOrNull(input.hyChange, HY_CHANGE),
        )
        val volatility = average(listOf(stages["vix"], stages["term"], stages["vvix"]))
        val credit = average(listOf(stages["hyLevel"], stages["hyChange"]))
        val score = average(listOf(volatility, credit))
        return RiskResult(stages, volatility, credit, score, level(score), VERSION)
    }

    // 기준일까지 공개된 마지막 값에서, 28일 전이나 그 이전 가장 가까운 값을 뺀다
    fun hyChange(series: List<Pair<LocalDate, Double>>, asOf: LocalDate): Double? {
        val known = series.filter { !it.first.isAfter(asOf) }.sortedBy { it.first }
        if (known.isEmpty()) return null
        val latest = known.last()
        val before = known.lastOrNull { !it.first.isAfter(latest.first.minusDays(CHANGE_DAYS)) } ?: return null
        return latest.second - before.second
    }

    // 기준일까지 두 시리즈가 모두 있는 가장 최근 같은 날짜끼리 나눈다. 같은 날짜가 없거나 분모가 0이면 null
    fun ratio(top: List<Pair<LocalDate, Double>>, bottom: List<Pair<LocalDate, Double>>, asOf: LocalDate): Pair<LocalDate, Double>? {
        val topByDate = top.toMap()
        val bottomByDate = bottom.toMap()
        val date = topByDate.keys.filter { !it.isAfter(asOf) && it in bottomByDate }.maxOrNull() ?: return null
        val divisor = bottomByDate.getValue(date)
        if (divisor == 0.0) return null
        return date to topByDate.getValue(date) / divisor
    }

    private fun average(values: List<Number?>): Double? {
        val present = values.filterNotNull().map { it.toDouble() }
        return if (present.isEmpty()) null else present.average()
    }
}
