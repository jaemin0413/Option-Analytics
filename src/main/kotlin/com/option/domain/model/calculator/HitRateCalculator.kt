package com.option.domain.model.calculator

import com.option.domain.model.calculator.ta.Grade
import com.option.domain.model.calculator.ta.TaRules
import com.option.domain.model.dto.response.DirectionStat
import com.option.domain.model.dto.response.DirectionStats
import com.option.domain.model.dto.response.DistanceStat
import com.option.domain.model.dto.response.ExperimentRow
import com.option.domain.model.dto.response.GradeStat
import com.option.domain.model.dto.response.HitRateResponse
import com.option.domain.model.dto.response.QuintileStat
import com.option.domain.model.dto.response.RangeStats
import com.option.domain.model.dto.response.StatRow
import com.option.domain.model.vo.HitRateVerdict
import java.time.LocalDate
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

// 성적 표본 한 행. 수익률은 비율 그대로다
class HitRateSample(
    val session: LocalDate,
    val grade: Grade,
    val score: Double,
    val raw: Double,
    val ret: Double,
    // 전 거래일에서 기준일까지의 수익률. 전일 방향 유지 기준선에 쓴다
    val prevRet: Double?,
    // 실험 규칙 입력. CNN 값, 스큐 252일 백분위, IV30 나누기 IV60, 다음 5거래일 안에 실적이나 FOMC가 있는지
    val fearGreed: Double?,
    val skewPercentile: Double?,
    val termRatio: Double?,
    val earningsOrFomc: Boolean,
    // TaRules.CATEGORIES 순서의 범주 값
    val categories: List<Double?>,
    // TaRules.INDICATORS 순서의 투표
    val votes: List<Double?>,
)

// 과거 성적 집계. 표본을 기준일 순서로 하루치씩 받아 화면 한 장의 숫자를 낸다
// 적중은 공식 등급이 있는 행만 센다. 상승 쪽은 수익률 > 0, 하락 쪽은 < 0이 맞음이고 0은 둘 다 빗나감이다
class HitRateCalculator(private val horizon: Int, private val backtest: Boolean) {

    // 한 대상의 건수, 적중, 오른 행 수와 날짜별 순위 상관
    private class Tally {
        var count = 0
        var hits = 0
        var ups = 0
        private val ics = mutableListOf<Double>()

        // 그날 방향을 낸 행만 센다. 값이 0이거나 없으면 방향이 없다
        fun add(rows: List<HitRateSample>, value: (HitRateSample) -> Double?) {
            val values = DoubleArray(rows.size)
            val returns = DoubleArray(rows.size)
            var n = 0
            for (row in rows) {
                val v = value(row)
                if (v == null || v == 0.0) continue
                values[n] = v
                returns[n] = row.ret
                n++
                if (isHit(v, row.ret)) hits++
                if (row.ret > 0) ups++
            }
            count += n
            if (n >= MIN_IC_ROWS) {
                val ic = rankCorrelation(values.copyOf(n), returns.copyOf(n))
                if (ic != null) ics += ic
            }
        }

        fun ic(): Double? = if (ics.isEmpty()) null else ics.average()
    }

    private var all = 0
    private var neutral = 0
    private var reference = 0
    private var since: LocalDate? = null
    private var until: LocalDate? = null
    private val composite = Tally()
    private val raw = Tally()
    private var priorHits = 0
    private var trendHits = 0
    private val up = Tally()
    private val down = Tally()
    private val gradeCounts = IntArray(GRADES.size)
    private val gradeHits = IntArray(GRADES.size)
    private val gradeReturns = DoubleArray(GRADES.size)
    private val appDiffs = mutableListOf<Double>()
    private val gradeDiffs = mutableListOf<Double>()
    private val officialScores = mutableListOf<Pair<Double, Double>>()
    private val categories = TaRules.CATEGORIES.map { Tally() }
    private val indicators = TaRules.INDICATORS.map { Tally() }
    private val experiments = EXPERIMENTS.map { Tally() }

    // 같은 기준일 행을 한 번에 넣는다. 날짜별 순위 상관과 결론 판정이 하루 단위라서다
    fun addDay(rows: List<HitRateSample>) {
        all += rows.size
        if (since == null) since = rows.first().session
        until = rows.first().session
        reference += rows.count { it.grade == Grade.REFERENCE }
        val official = rows.filter { it.grade != Grade.REFERENCE }
        val scored = official.filter { it.grade != Grade.NEUTRAL }
        neutral += official.size - scored.size

        composite.add(scored) { it.score }
        raw.add(scored) { it.raw }
        up.add(scored.filter { it.score > 0 }) { it.score }
        down.add(scored.filter { it.score < 0 }) { it.score }
        priorHits += scored.count { isHit(it.prevRet, it.ret) }
        trendHits += scored.count { isHit(it.categories[TREND], it.ret) }
        for (row in official) {
            val i = GRADES.indexOf(row.grade)
            gradeCounts[i]++
            if (isHit(row.score, row.ret)) gradeHits[i]++
            gradeReturns[i] += row.ret
            officialScores += row.score to row.ret
        }

        // 결론은 날짜마다 앱 적중률에서 같은 표본의 늘 상승 비율을 뺀 값으로 본다
        if (scored.isNotEmpty()) {
            appDiffs += (scored.count { isHit(it.score, it.ret) } - scored.count { it.ret > 0 }) * 100.0 / scored.size
        }
        // 등급별 결론은 뚜렷과 쪽이 같은 날 둘 다 있는 날만 비교한다
        val strong = scored.filter { it.grade == Grade.STRONG_UP || it.grade == Grade.STRONG_DOWN }
        val side = scored.filter { it.grade == Grade.UP || it.grade == Grade.DOWN }
        if (strong.isNotEmpty() && side.isNotEmpty()) gradeDiffs += hitRate(strong) - hitRate(side)

        categories.forEachIndexed { i, tally -> tally.add(official) { it.categories[i] } }
        indicators.forEachIndexed { i, tally -> tally.add(official) { it.votes[i] } }
        experiments.forEachIndexed { i, tally -> tally.add(official) { experimentVote(it, EXPERIMENTS[i]) } }
    }

    // 다 넣은 뒤 화면 한 장으로 묶는다. 범위와 맥스페인 카드는 따로 읽어 받고 SPY 현재값은 서비스가 붙인다
    fun result(asOf: LocalDate?, ranges: RangeStats, maxPain: DistanceStat?): HitRateResponse {
        val scored = composite.count
        val verdict = when {
            scored == 0 -> HitRateVerdict.PENDING
            appDiffs.size < MIN_DAYS -> HitRateVerdict.EARLY
            else -> compare(appDiffs, horizon)
        }
        val strongCount = gradeCounts[GRADES.indexOf(Grade.STRONG_UP)] + gradeCounts[GRADES.indexOf(Grade.STRONG_DOWN)]
        val sideCount = gradeCounts[GRADES.indexOf(Grade.UP)] + gradeCounts[GRADES.indexOf(Grade.DOWN)]
        val gradeVerdict = when {
            strongCount == 0 || sideCount == 0 -> HitRateVerdict.EMPTY
            gradeDiffs.size < MIN_DAYS -> HitRateVerdict.EARLY
            else -> compare(gradeDiffs, horizon)
        }

        val grades = GRADES.mapIndexed { i, grade ->
            val count = gradeCounts[i]
            val neutralGrade = grade == Grade.NEUTRAL
            GradeStat(
                id = grade,
                count = count,
                hits = if (neutralGrade) null else gradeHits[i],
                rate = if (neutralGrade) null else percent(gradeHits[i], count),
                value = if (count == 0) null else gradeReturns[i] / count * 100,
            )
        }

        // 공식 평가 행을 점수 순으로 다섯 묶음으로 나눈다
        val sorted = officialScores.sortedBy { it.first }
        val quintiles = (0 until 5).map { i ->
            val slice = sorted.subList(sorted.size * i / 5, sorted.size * (i + 1) / 5)
            QuintileStat(slice.size, if (slice.isEmpty()) null else slice.map { it.second }.average() * 100)
        }

        return HitRateResponse(
            asOf = if (all == 0) null else asOf,
            since = since,
            until = until,
            // 표본은 쿼리에서 지금 버전 행만 거른다
            calibration = TaRules.CALIBRATION_VERSION,
            tradingDays = appDiffs.size,
            verdict = verdict,
            all = all,
            scored = scored,
            hits = composite.hits,
            neutral = neutral,
            reference = reference,
            rate = percent(composite.hits, scored),
            baseline = percent(composite.ups, scored),
            prior = percent(priorHits, scored),
            trend = percent(trendHits, scored),
            ic = composite.ic(),
            rawIc = raw.ic(),
            directions = DirectionStats(
                DirectionStat(up.count, up.hits, percent(up.hits, up.count)),
                DirectionStat(down.count, down.hits, percent(down.hits, down.count)),
            ),
            grades = grades,
            gradeVerdict = gradeVerdict,
            quintiles = quintiles,
            categories = TaRules.CATEGORIES.mapIndexed { i, id -> statRow(id, categories[i], false) },
            indicators = TaRules.INDICATORS.mapIndexed { i, id -> statRow(id, indicators[i], id in TaRules.DISPLAY_ONLY) },
            experiments = EXPERIMENTS.mapIndexed { i, id ->
                val row = statRow(id, experiments[i], false)
                ExperimentRow(row.id, row.count, row.rate, row.baseline, row.ic, row.unavailable, row.displayOnly, null)
            },
            ranges = ranges,
            maxPain = maxPain,
        )
    }

    private fun statRow(id: String, tally: Tally, displayOnly: Boolean): StatRow {
        val unavailable = backtest && id in BACKTEST_UNAVAILABLE
        return StatRow(id, tally.count, percent(tally.hits, tally.count), percent(tally.ups, tally.count), tally.ic(), unavailable, displayOnly)
    }

    companion object {
        val GRADES = listOf(Grade.STRONG_DOWN, Grade.DOWN, Grade.NEUTRAL, Grade.UP, Grade.STRONG_UP)
        val EXPERIMENTS = listOf("sentiment", "skew", "termContrarian", "termMomentum")

        private val TREND = TaRules.CATEGORIES.indexOf("trend")
        private const val MIN_DAYS = 20
        private const val MIN_IC_ROWS = 3
        private const val SIMILAR_BAND = 1.0
        private const val TERM_INVERTED = 1.10
        private const val SKEW_HIGH = 90.0
        private const val SKEW_LOW = 10.0

        // 백테스트에는 일별 미결제약정과 옵션 IV 기록이 없다
        private val BACKTEST_UNAVAILABLE = setOf("positioning", "maxpain", "walls", "skew", "termContrarian", "termMomentum")

        // 방향이 없거나 수익률이 0이면 빗나감이다
        fun isHit(direction: Double?, ret: Double): Boolean =
            direction != null && ((direction > 0 && ret > 0) || (direction < 0 && ret < 0))

        private fun hitRate(rows: List<HitRateSample>): Double = rows.count { isHit(it.score, it.ret) } * 100.0 / rows.size

        private fun percent(part: Int, whole: Int): Double? = if (whole == 0) null else part * 100.0 / whole

        // 날짜별 차이의 평균이 1%p와 SE 두 배 중 큰 값 안이면 비슷하다
        // 5일과 20일 수익률은 날짜끼리 겹치니 SE의 표본 수를 날짜 수 나누기 기간으로 본다
        fun compare(diffs: List<Double>, horizon: Int): HitRateVerdict {
            val mean = diffs.average()
            val se = if (diffs.size < 2) 0.0 else sampleSd(diffs, mean) / sqrt(diffs.size.toDouble() / horizon)
            return when {
                abs(mean) <= max(SIMILAR_BAND, 2 * se) -> HitRateVerdict.SIMILAR
                mean > 0 -> HitRateVerdict.HIGHER
                else -> HitRateVerdict.LOWER
            }
        }

        private fun sampleSd(values: List<Double>, mean: Double): Double =
            sqrt(values.sumOf { (it - mean) * (it - mean) } / (values.size - 1))

        // 실험 규칙 투표. 엔진이 실험 투표를 저장하지 않아 저장된 입력값으로 여기서 낸다
        fun experimentVote(row: HitRateSample, id: String): Double? = when (id) {
            "sentiment" -> sentimentTrendVote(row.fearGreed)
            "skew" -> skewVote(row.skewPercentile)
            "termContrarian" -> termVote(row, 0.5)
            "termMomentum" -> termVote(row, -0.5)
            else -> null
        }

        // 55~75와 25~45는 끝값을 구간에 넣는다
        fun sentimentTrendVote(value: Double?): Double? = when {
            value == null -> null
            value in 55.0..75.0 -> 0.5
            value in 25.0..45.0 -> -0.5
            else -> 0.0
        }

        // 스큐가 직전 252일 중 높으면 하락 쪽, 낮으면 상승 쪽이다
        fun skewVote(percentile: Double?): Double? = when {
            percentile == null -> null
            percentile >= SKEW_HIGH -> -0.5
            percentile <= SKEW_LOW -> 0.5
            else -> 0.0
        }

        // 기간구조가 1.10 이상이면 두 가설이 반대쪽에 건다. 다음 5거래일 안에 실적이나 FOMC가 있으면 둘 다 0이다
        private fun termVote(row: HitRateSample, vote: Double): Double? = when {
            row.termRatio == null -> null
            row.earningsOrFomc -> 0.0
            row.termRatio >= TERM_INVERTED -> vote
            else -> 0.0
        }

        // 날짜 하나의 순위 상관. 동률은 평균 순위를 주고, 한쪽 값이 모두 같으면 null이다
        fun rankCorrelation(x: DoubleArray, y: DoubleArray): Double? {
            val rx = ranks(x)
            val ry = ranks(y)
            val mx = rx.average()
            val my = ry.average()
            var sxy = 0.0
            var sxx = 0.0
            var syy = 0.0
            for (i in rx.indices) {
                sxy += (rx[i] - mx) * (ry[i] - my)
                sxx += (rx[i] - mx) * (rx[i] - mx)
                syy += (ry[i] - my) * (ry[i] - my)
            }
            val denominator = sqrt(sxx * syy)
            return if (denominator == 0.0) null else sxy / denominator
        }

        // 1부터 시작하는 오름차순 순위. 같은 값은 차지한 자리의 평균 순위를 받는다
        private fun ranks(values: DoubleArray): DoubleArray {
            val sorted = values.sortedArray()
            return DoubleArray(values.size) { i ->
                val below = countBelow(sorted, values[i], false)
                val belowOrEqual = countBelow(sorted, values[i], true)
                (below + belowOrEqual + 1) / 2.0
            }
        }

        // 정렬된 배열에서 v보다 작은 값의 수. orEqual이면 v 이하의 수
        private fun countBelow(sorted: DoubleArray, v: Double, orEqual: Boolean): Int {
            var low = 0
            var high = sorted.size
            while (low < high) {
                val mid = (low + high) / 2
                if (sorted[mid] < v || (orEqual && sorted[mid] == v)) low = mid + 1 else high = mid
            }
            return low
        }
    }
}
