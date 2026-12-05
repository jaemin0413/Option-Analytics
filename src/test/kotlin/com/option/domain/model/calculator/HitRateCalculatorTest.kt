package com.option.domain.model.calculator

import com.option.domain.model.calculator.ta.Grade
import com.option.domain.model.calculator.ta.TaRules
import com.option.domain.model.dto.response.RangeStat
import com.option.domain.model.dto.response.RangeStats
import com.option.domain.model.vo.HitRateVerdict
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.within
import org.junit.jupiter.api.Test
import java.time.LocalDate
import kotlin.math.sqrt

class HitRateCalculatorTest {
    @Test
    fun `순위 상관은 동률에 평균 순위를 주고 한쪽이 모두 같으면 null이다`() {
        // x 순위 1, 2.5, 2.5, 4
        val ic = HitRateCalculator.rankCorrelation(doubleArrayOf(1.0, 2.0, 2.0, 3.0), doubleArrayOf(10.0, 20.0, 30.0, 40.0))
        assertThat(ic!!).isCloseTo(4.5 / sqrt(22.5), within(1e-12))
        assertThat(HitRateCalculator.rankCorrelation(doubleArrayOf(0.5, 0.5, 0.5), doubleArrayOf(1.0, 2.0, 3.0))).isNull()
    }

    @Test
    fun `차이 평균이 1퍼센트포인트와 SE 두 배 중 큰 값 안이면 비슷하다`() {
        assertThat(HitRateCalculator.compare(List(20) { 2.0 }, 5)).isEqualTo(HitRateVerdict.HIGHER)
        assertThat(HitRateCalculator.compare(List(20) { -0.5 }, 1)).isEqualTo(HitRateVerdict.SIMILAR)
        // 평균 2지만 날마다 흔들린다. 5일 기간이면 20일 표본을 4로 봐서 SE가 커진다
        val noisy = List(20) { if (it % 2 == 0) 5.0 else -1.0 }
        assertThat(HitRateCalculator.compare(noisy, 1)).isEqualTo(HitRateVerdict.HIGHER)
        assertThat(HitRateCalculator.compare(noisy, 5)).isEqualTo(HitRateVerdict.SIMILAR)
    }

    @Test
    fun `수익률 0은 상승 쪽과 하락 쪽 모두 빗나감이다`() {
        assertThat(HitRateCalculator.isHit(10.0, 0.0)).isFalse
        assertThat(HitRateCalculator.isHit(-10.0, 0.0)).isFalse
        assertThat(HitRateCalculator.isHit(-10.0, -0.01)).isTrue
        assertThat(HitRateCalculator.isHit(null, 0.01)).isFalse
    }

    @Test
    fun `시장 심리 추세 실험은 55에서 75 사이 상승, 25에서 45 사이 하락이다`() {
        val votes = listOf(24.9, 25.0, 45.0, 50.0, 55.0, 75.0, 75.1, null).map { HitRateCalculator.sentimentTrendVote(it) }
        assertThat(votes).containsExactly(0.0, -0.5, -0.5, 0.0, 0.5, 0.5, 0.0, null)
    }

    @Test
    fun `스큐 실험은 252일 백분위 90 이상이면 하락 쪽, 10 이하면 상승 쪽이다`() {
        val votes = listOf(95.0, 90.0, 50.0, 10.0, 3.0, null).map { HitRateCalculator.skewVote(it) }
        assertThat(votes).containsExactly(-0.5, -0.5, 0.0, 0.5, 0.5, null)
    }

    private fun sample(day: LocalDate, grade: Grade, score: Double) = HitRateSample(
        session = day, grade = grade, score = score, raw = score, ret = 0.01, prevRet = null,
        fearGreed = null, skewPercentile = null, termRatio = null, earningsOrFomc = false,
        categories = TaRules.CATEGORIES.map { null }, votes = TaRules.INDICATORS.map { null },
    )

    private fun gradeVerdict(days: Int): HitRateVerdict {
        val calculator = HitRateCalculator(1, false)
        val start = LocalDate.of(2026, 1, 1)
        repeat(days) { calculator.addDay(listOf(sample(start.plusDays(it.toLong()), Grade.STRONG_UP, 20.0), sample(start.plusDays(it.toLong()), Grade.UP, 8.0))) }
        val none = RangeStat(null, null, 0, null, null, null, null)
        return calculator.result(start, RangeStats(none, none), null).gradeVerdict
    }

    @Test
    fun `등급별 결론은 뚜렷과 쪽이 같은 날 있는 날이 20일 미만이면 EARLY다`() {
        assertThat(gradeVerdict(1)).isEqualTo(HitRateVerdict.EARLY)
        assertThat(gradeVerdict(19)).isEqualTo(HitRateVerdict.EARLY)
        assertThat(gradeVerdict(20)).isEqualTo(HitRateVerdict.SIMILAR)
    }
}
