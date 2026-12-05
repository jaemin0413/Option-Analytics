package com.option.domain.model.calculator

import com.option.domain.market.vo.OptionType.CALL
import com.option.domain.market.vo.OptionType.PUT
import com.option.domain.model.vo.FearGreedRating
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.within
import org.junit.jupiter.api.Test
import java.time.LocalDate
import kotlin.math.sqrt

class TaCalculatorTest {
    private val base = LocalDate.of(2026, 1, 1)
    private val all = RiskInput(19.26, 19.26 / 20.78, 89.93, 351.0, 11.0)

    @Test
    fun `위험도 경계값은 한 단계 위`() {
        val cuts = listOf(17.6, 22.7, 28.5)
        assertThat(listOf(17.59, 17.6, 22.7, 28.49, 28.5).map { RiskCalculator.stage(it, cuts) }).containsExactly(0, 1, 2, 2, 3)
        val overall = listOf(0.75, 1.5, 2.25)
        assertThat(listOf(0.74, 0.75, 1.5, 2.25).map { RiskCalculator.stage(it, overall) }).containsExactly(0, 1, 2, 3)
    }

    @Test
    fun `위험도 2026-12-01은 보통이고 빈 묶음은 종합에서 빠진다`() {
        val today = RiskCalculator.calculate(all)
        assertThat(today.volatility).isCloseTo(2.0 / 3, within(1e-9))
        assertThat(today.credit).isEqualTo(1.0)
        assertThat(today.level).isEqualTo(RiskLevel.NORMAL)
        assertThat(listOf(today.volatility, today.credit, null).map { RiskCalculator.level(it) }).containsExactly(RiskLevel.LOW, RiskLevel.NORMAL, null)

        val creditGone = RiskCalculator.calculate(all.copy(hyLevel = null, hyChange = null))
        assertThat(creditGone.credit).isNull()
        assertThat(creditGone.score).isEqualTo(creditGone.volatility)

        val none = RiskCalculator.calculate(RiskInput(null, null, null, null, null))
        assertThat(none.level).isNull()
    }

    @Test
    fun `HY 변화는 28일 전이나 그 이전 가장 가까운 값과 비교한다`() {
        val series = listOf(
            LocalDate.of(2026, 11, 3) to 340.0,
            LocalDate.of(2026, 11, 4) to 345.0,
            LocalDate.of(2026, 12, 1) to 351.0,
            LocalDate.of(2026, 12, 2) to 999.0,
        )
        // 12-01 기준 28일 전은 11-03
        assertThat(RiskCalculator.hyChange(series, LocalDate.of(2026, 12, 1))).isEqualTo(11.0)
        assertThat(RiskCalculator.hyChange(series.drop(1), LocalDate.of(2026, 12, 1))).isNull()
    }

    @Test
    fun `비율 지표는 두 시리즈가 모두 있는 가장 최근 같은 날짜끼리 나눈다`() {
        val vix = listOf(LocalDate.of(2026, 11, 30) to 20.0, LocalDate.of(2026, 12, 1) to 21.0)
        val vix3m = listOf(LocalDate.of(2026, 11, 30) to 25.0)
        assertThat(RiskCalculator.ratio(vix, vix3m, LocalDate.of(2026, 12, 1))).isEqualTo(LocalDate.of(2026, 11, 30) to 0.8)
    }

    private fun quote(days: Long, strike: Double, type: com.option.domain.market.vo.OptionType, iv: Double, delta: Double? = null) =
        OptionRow(base.plusDays(days), strike, type, iv = iv, delta = delta)

    @Test
    fun `IV30 IV60 스큐 기간구조를 손계산과 맞춘다`() {
        // 만기 20일 IV 0.20, 40일 0.30, 80일 0.35. 현재가 100
        val rows = listOf(
            quote(20, 100.0, CALL, 0.20, 0.50), quote(20, 100.0, PUT, 0.20, -0.50),
            quote(20, 90.0, PUT, 0.24, -0.25), quote(20, 110.0, CALL, 0.18, 0.25),
            quote(40, 100.0, CALL, 0.30, 0.50), quote(40, 100.0, PUT, 0.30, -0.50),
            quote(40, 90.0, PUT, 0.38, -0.27), quote(40, 110.0, CALL, 0.30, 0.24),
            quote(80, 100.0, CALL, 0.35, 0.50), quote(80, 100.0, PUT, 0.35, -0.50),
        )
        val result = OptionIvCalculator.summarize(rows, 100.0, base)

        // 총분산 0.04*20과 0.09*40의 중간으로 sqrt(2.2 / 30)이다
        assertThat(result.iv30).isCloseTo(sqrt(2.2 / 30), within(1e-9))
        // 총분산 0.09*40과 0.1225*80의 중간 6.7로 sqrt(6.7 / 60)이다
        assertThat(result.iv60).isCloseTo(sqrt(6.7 / 60), within(1e-9))
        assertThat(result.termStructure).isCloseTo(sqrt(2.2 / 30) / sqrt(6.7 / 60), within(1e-9))
        // 풋과 콜 IV를 각각 총분산으로 보간한 뒤 뺀다
        val put30 = sqrt((0.24 * 0.24 * 20 + (0.38 * 0.38 * 40 - 0.24 * 0.24 * 20) / 2) / 30)
        val call30 = sqrt((0.18 * 0.18 * 20 + (0.30 * 0.30 * 40 - 0.18 * 0.18 * 20) / 2) / 30)
        assertThat(result.skew30).isCloseTo(put30 - call30, within(1e-9))
    }

    @Test
    fun `IV60을 사이에 둔 만기가 없으면 결측이고 델타가 멀면 스큐도 결측`() {
        val rows = listOf(quote(20, 100.0, CALL, 0.2), quote(20, 100.0, PUT, 0.2), quote(40, 100.0, CALL, 0.3), quote(40, 100.0, PUT, 0.3))
        val result = OptionIvCalculator.summarize(rows, 100.0, base)
        assertThat(result.iv30).isNotNull()
        assertThat(result.iv60).isNull()
        assertThat(result.skew30).isNull()
    }

    @Test
    fun `시장 폭은 SMA50 위 종목 비율이고 표본이 모자라면 결측`() {
        val rising = (1..60).map { it.toDouble() }
        val falling = rising.reversed()
        val short = (1..10).map { it.toDouble() }
        val breadth = MarketBreadthCalculator.aboveSma50(listOf(rising, rising, rising, falling, short), 4)
        assertThat(breadth.counted).isEqualTo(4)
        assertThat(breadth.above).isEqualTo(3)
        assertThat(breadth.percentAboveSma50).isEqualTo(75.0)
        assertThat(MarketBreadthCalculator.aboveSma50(listOf(rising, falling, short), 3).percentAboveSma50).isNull()
    }

    @Test
    fun `CNN이 준 구간 글자를 읽고 모르는 글자는 null이다`() {
        assertThat(FearGreedRating.fromCnn("extreme fear")).isEqualTo(FearGreedRating.EXTREME_FEAR)
        assertThat(FearGreedRating.fromCnn(" Greed ")).isEqualTo(FearGreedRating.GREED)
        assertThat(FearGreedRating.fromCnn("odd")).isNull()
        assertThat(FearGreedRating.fromCnn(null)).isNull()
    }

    @Test
    fun `CNN 구간 경계값은 위 구간에 든다`() {
        val values = listOf(24.9, 25.0, 44.9, 45.0, 54.9, 55.0, 74.9, 75.0)
        assertThat(values.map { FearGreedRating.of(it) }).containsExactly(
            FearGreedRating.EXTREME_FEAR, FearGreedRating.FEAR, FearGreedRating.FEAR, FearGreedRating.NEUTRAL,
            FearGreedRating.NEUTRAL, FearGreedRating.GREED, FearGreedRating.GREED, FearGreedRating.EXTREME_GREED,
        )
    }
}
