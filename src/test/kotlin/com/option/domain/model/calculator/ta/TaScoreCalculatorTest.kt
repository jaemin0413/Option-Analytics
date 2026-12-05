package com.option.domain.model.calculator.ta

import com.option.domain.market.util.SessionCalendar
import com.option.domain.model.calculator.ta.TaScoreCalculator.aggregate
import com.option.domain.model.calculator.ta.TaScoreCalculator.eventFactor
import com.option.domain.model.calculator.ta.TaScoreCalculator.grade
import com.option.domain.model.calculator.ta.TaScoreCalculator.sentimentVote
import com.option.domain.model.calculator.ta.TaScoreCalculator.vrVote
import com.option.domain.model.calculator.ta.TaScoreCalculator.wallVote
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.DayOfWeek
import java.time.LocalDate

// 목업 check.ts의 경계표를 옮긴 것
class TaScoreCalculatorTest {

    @Test
    fun `VR 경계와 결측`() {
        val cases = listOf(70.0 to 1.0, 70.1 to 0.0, 299.9 to 0.0, 300.0 to -0.5, 449.9 to -0.5, 450.0 to -1.0)
        for ((value, expected) in cases) assertThat(vrVote(value)).describedAs("VR $value").isEqualTo(expected)
        assertThat(vrVote(null)).isNull()
    }

    @Test
    fun `CNN 공포탐욕 경계`() {
        val cases = listOf(15.0 to 1.0, 16.0 to 0.5, 25.0 to 0.0, 75.0 to 0.0, 76.0 to -0.5, 85.0 to -1.0)
        for ((value, expected) in cases) assertThat(sentimentVote(value)).describedAs("CNN $value").isEqualTo(expected)
    }

    @Test
    fun `GEX 벽 투표`() {
        assertThat(wallVote(100.1, 100.0, 110.0, 8.0, true)).describedAs("GEX 양수 풋 받침").isEqualTo(0.5)
        assertThat(wallVote(109.9, 100.0, 110.0, 8.0, true)).describedAs("GEX 양수 콜 천장").isEqualTo(-0.5)
        assertThat(wallVote(100.1, 100.0, 110.0, 8.0, false)).describedAs("GEX 음수면 받침 표 없음").isEqualTo(0.0)
        assertThat(wallVote(111.0, 100.0, 110.0, 8.0, false)).describedAs("GEX 음수여도 돌파").isEqualTo(1.0)
        assertThat(wallVote(98.0, 100.0, 110.0, 8.0, false)).describedAs("GEX 음수여도 이탈").isEqualTo(-1.0)
        assertThat(wallVote(105.0, 100.0, 110.0, 24.0, true)).describedAs("양쪽 다 가까우면 0").isEqualTo(0.0)
    }

    @Test
    fun `등급 경계는 반올림 전 점수와 같은 쪽 과반으로 본다`() {
        for (valid in 6..8) for (sign in listOf(-1.0, 1.0)) {
            val majority = valid / 2 + 1
            val side = if (sign > 0) Grade.UP else Grade.DOWN
            val strong = if (sign > 0) Grade.STRONG_UP else Grade.STRONG_DOWN
            assertThat(grade(sign * 5.999, majority, valid)).isEqualTo(Grade.NEUTRAL)
            assertThat(grade(sign * 6, majority, valid)).isEqualTo(side)
            assertThat(grade(sign * 16.899999, majority, valid)).isEqualTo(side)
            assertThat(grade(sign * 16.9, majority, valid)).isEqualTo(strong)
            assertThat(grade(sign * 99, majority - 1, valid)).describedAs("과반이 안 되면 뚜렷 아님").isEqualTo(side)
        }
        assertThat(grade(100.0, 5, 5)).describedAs("유효 6개 미만은 참고값").isEqualTo(Grade.REFERENCE)
    }

    @Test
    fun `범주 집계와 이벤트 계수`() {
        val split = categories { i -> if (i < 4) 1.0 else -1.0 }
        val splitSummary = aggregate(split, false, false)
        assertThat(splitSummary.score).isEqualTo(0.0)
        assertThat(splitSummary.split).isTrue()

        val allUp = categories { 1.0 }
        assertThat(aggregate(allUp, true, false).score).describedAs("거시 계수 한 번").isEqualTo(80.0)
        assertThat(aggregate(allUp, false, true).score).describedAs("실적 계수").isEqualTo(50.0)
        assertThat(aggregate(allUp, false, false).score).isEqualTo(100.0)
        assertThat(eventFactor(true, true)).describedAs("거시와 실적을 곱한다").isEqualTo(0.4)

        val zeros = categories { i -> if (i < 3) 1.0 else 0.0 }
        assertThat(aggregate(zeros, false, false).valid).describedAs("0인 범주도 유효").isEqualTo(8)

        val small = categories { 0.18 }
        assertThat(aggregate(small, true, false).grade).describedAs("계수를 곱한 뒤 등급").isEqualTo(Grade.UP)

        assertThat(TaRules.CALIBRATION_VERSION).isEqualTo("calib-v1")

        val five = categories { i -> if (i < 5) 1.0 else null }
        val six = categories { i -> if (i < 6) 1.0 else null }
        assertThat(aggregate(five, false, false).grade).isEqualTo(Grade.REFERENCE)
        assertThat(aggregate(six, false, false).grade).isNotEqualTo(Grade.REFERENCE)
    }

    @Test
    fun `OBV와 VR은 한 묶음이고 표시만 하는 지표는 빠진다`() {
        val votes = TaRules.INDICATORS.associateWith<String, Double?> { null }.toMutableMap()
        votes["obv"] = 0.5
        votes["vr"] = -1.0
        votes["cmf"] = 0.5
        votes["mfi"] = 1.0
        votes["atr"] = 1.0
        votes["pcr"] = 0.5
        votes["iv"] = -1.0
        votes["breadth"] = -0.5

        val categories = TaScoreCalculator.categoryValues(votes)

        assertThat(categories["volume"]).isEqualTo(listOf((0.5 - 1.0) / 2, 0.5, 1.0).average())
        assertThat(categories["volatility"]).describedAs("ATR은 표시만").isNull()
        assertThat(categories["options"]).describedAs("옵션 심리는 PCR 하나").isEqualTo(0.5)
        assertThat(categories["market"]).describedAs("CNN이 없으면 폭 하나").isEqualTo(-0.5)
    }

    @Test
    fun `바깥 입력이 null이면 그 지표만 결측이다`() {
        val bars = (0 until 30).map { i ->
            val close = 100.0 + i
            Bar(LocalDate.of(2026, 1, 1).plusDays(i.toLong()), close, close + 1, close - 1, close, 1000.0, null)
        }
        val series = IndicatorSeries(bars)
        val close = bars.last().close

        val empty = TaScoreCalculator.score(series, bars.lastIndex, OutsideInputs())
        for (id in listOf("maxpain", "walls", "pcr", "iv", "sentiment", "breadth")) {
            assertThat(empty.votes[id]).describedAs(id).isNull()
        }
        assertThat(empty.categories["positioning"]).isNull()

        val inputs = OutsideInputs(
            maxPain = close + 2.5, weeklySigma = 10.0, putWall = close - 1, callWall = close + 20,
            gexPositive = true, pcrPercentile = 95.0, ivRank = 80.0, fearGreed = 10.0,
        )
        val filled = TaScoreCalculator.score(series, bars.lastIndex, inputs)
        assertThat(filled.votes["maxpain"]).describedAs("0.25σ는 포함").isEqualTo(0.5)
        assertThat(filled.votes["walls"]).isEqualTo(0.5)
        assertThat(filled.extras["walls"]).isEqualTo(close + 20)
        assertThat(filled.votes["pcr"]).isEqualTo(0.5)
        assertThat(filled.values["iv"]).isEqualTo(80.0)
        assertThat(filled.votes["iv"]).describedAs("IV 순위는 표시만").isNull()
        assertThat(filled.categories["market"]).describedAs("폭이 없으면 CNN 하나").isEqualTo(1.0)

        val noGex = TaScoreCalculator.score(series, bars.lastIndex, inputs.copy(gexPositive = null))
        assertThat(noGex.votes["walls"]).isNull()
    }

    @Test
    fun `이벤트 창은 기준일 다음 거래일부터 5거래일이다`() {
        val holidays = setOf(LocalDate.of(2026, 11, 26), LocalDate.of(2026, 12, 25))
        val sessions = generateSequence(LocalDate.of(2026, 11, 2)) { it.plusDays(1) }
            .takeWhile { it.isBefore(LocalDate.of(2027, 1, 1)) }
            .filter { it.dayOfWeek != DayOfWeek.SATURDAY && it.dayOfWeek != DayOfWeek.SUNDAY && it !in holidays }
            .toList()
        val calendar = SessionCalendar(sessions)
        val jobs = LocalDate.of(2026, 12, 4)

        assertThat(TaScoreCalculator.eventWindow(calendar, jobs)).describedAs("당일은 뺀다").doesNotContain(jobs)
        assertThat(TaScoreCalculator.eventWindow(calendar, LocalDate.of(2026, 11, 27)))
            .describedAs("주말을 건너 다섯째 거래일").contains(jobs)
        assertThat(TaScoreCalculator.eventWindow(calendar, LocalDate.of(2026, 11, 25)))
            .describedAs("휴장일 11-26을 빼면 12-04는 여섯째").doesNotContain(jobs)
            .hasSize(5)
    }

    private fun categories(value: (Int) -> Double?): Map<String, Double?> =
        TaRules.CATEGORIES.withIndex().associate { (i, id) -> id to value(i) }
}
