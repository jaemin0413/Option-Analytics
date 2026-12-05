package com.option.domain.model.calculator

import com.option.domain.market.vo.OptionType.CALL
import com.option.domain.market.vo.OptionType.PUT
import com.option.domain.market.util.SessionCalendar
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.within
import org.junit.jupiter.api.Test
import java.time.LocalDate
import kotlin.math.sqrt

class ModelCalculatorTest {
    private val expiry = LocalDate.of(2026, 11, 6)
    private val base = LocalDate.of(2026, 10, 30)

    @Test
    fun `tau는 거래일 수를 252로 나눈다 - 주말을 끼어도 다음 거래일은 1일`() {
        // 금요일 → 월요일
        val calendar = SessionCalendar(listOf(base, LocalDate.of(2026, 11, 2), LocalDate.of(2026, 11, 3)))
        val days = calendar.countBetween(base, LocalDate.of(2026, 11, 2))

        assertThat(days).isEqualTo(1)
        assertThat(ExpectedMoveCalculator.width(100.0, 0.252, days)).isCloseTo(100 * 0.252 * sqrt(1 / 252.0), within(1e-9))
    }

    @Test
    fun `ATM IV는 콜 풋 평균이고 대체가 아니다`() {
        val rows = listOf(OptionRow(expiry, 100.0, CALL, iv = 0.2), OptionRow(expiry, 100.0, PUT, iv = 0.3), OptionRow(expiry, 105.0, CALL, iv = 0.9))

        assertThat(ExpectedMoveCalculator.atmIv(rows, 101.0)).isEqualTo(AtmIv(0.25, 100.0, false))
    }

    @Test
    fun `ATM에 IV가 한쪽만 있으면 그 값을 쓰고 대체로 표시한다`() {
        val rows = listOf(OptionRow(expiry, 100.0, CALL, iv = null), OptionRow(expiry, 100.0, PUT, iv = 0.3))

        assertThat(ExpectedMoveCalculator.atmIv(rows, 100.0)).isEqualTo(AtmIv(0.3, 100.0, true))
    }

    @Test
    fun `ATM이 비면 가까운 순으로 2행사가까지만 찾는다`() {
        val strikes = listOf(90.0, 95.0, 100.0, 105.0, 110.0, 115.0)
        val rows = strikes.map { OptionRow(expiry, it, CALL, iv = if (it == 110.0) 0.4 else null) }

        assertThat(ExpectedMoveCalculator.atmIv(rows, 100.0)).isEqualTo(AtmIv(0.4, 110.0, true))
        assertThat(ExpectedMoveCalculator.atmIv(rows.map { it.copy(iv = if (it.strike == 115.0) 0.4 else null) }, 100.0)).isNull()
    }

    @Test
    fun `풋 집중 행사가는 절댓값이 가장 큰 행사가다`() {
        val rows = listOf(
            OptionRow(expiry, 90.0, PUT, gamma = 0.01, oi = 100),
            OptionRow(expiry, 95.0, PUT, gamma = 0.01, oi = 900),
            OptionRow(expiry, 110.0, CALL, gamma = 0.01, oi = 300),
            OptionRow(expiry, 120.0, CALL, gamma = 0.01, oi = 50),
        )

        val (call, put) = MaxPainCalculator.walls(rows, 100.0)

        assertThat(call).isEqualTo(110.0)
        assertThat(put).isEqualTo(95.0)
    }

    @Test
    fun `맥스페인은 내재가치 지급 총액이 최소인 행사가다`() {
        val rows = listOf(
            OptionRow(expiry, 90.0, CALL, oi = 100),
            OptionRow(expiry, 100.0, CALL, oi = 100),
            OptionRow(expiry, 110.0, CALL, oi = 100),
            OptionRow(expiry, 90.0, PUT, oi = 100),
            OptionRow(expiry, 100.0, PUT, oi = 100),
            OptionRow(expiry, 110.0, PUT, oi = 500),
        )

        // 행사가 90이면 콜 0 + 풋 10×100 + 풋 20×500 = 11000, 100이면 콜 1000 + 풋 5000 = 6000, 110이면 콜 3000 + 풋 1000 = 4000
        assertThat(MaxPainCalculator.maxPain(rows, 100.0)).isEqualTo(110.0)
    }

    @Test
    fun `OI가 없으면 맥스페인은 계산하지 않는다`() {
        assertThat(MaxPainCalculator.maxPain(listOf(OptionRow(expiry, 100.0, CALL)), 100.0)).isNull()
    }

    @Test
    fun `GEX는 콜 양수 풋 음수이고 그릭스 결측은 0이 아니라 결측률로 남는다`() {
        val rows = listOf(
            OptionRow(expiry, 100.0, CALL, gamma = 0.02, oi = 100),
            OptionRow(expiry, 100.0, PUT, gamma = 0.01, oi = 100),
            OptionRow(expiry, 105.0, CALL, gamma = null, oi = 100),
            OptionRow(expiry, 500.0, CALL, gamma = 0.5, oi = 9999),
        )

        val result = GexCalculator.compute(rows, 100.0, base, expiry)

        // 0.02×100×100×100²×0.01 = 20000, 풋 −10000. ±15% 밖 행사가 500은 제외
        assertThat(result.total).isCloseTo(10000.0, within(1e-9))
        assertThat(result.contracts).isEqualTo(3)
        assertThat(result.contractMissingRate).isCloseTo(1 / 3.0, within(1e-9))
        assertThat(result.oiMissingRate).isCloseTo(1 / 3.0, within(1e-9))
        assertThat(result.atmMissing).isTrue()
    }

    @Test
    fun `GEX 공식 기준은 계약 20개 이상 OI 가중 결측 15퍼센트 이하`() {
        val good = (1..19).map { OptionRow(expiry, 100.0 + it * 0.1, CALL, gamma = 0.01, oi = 100) } +
            OptionRow(expiry, 100.0, PUT, gamma = null, oi = 100)
        val thin = good.take(10)
        val bad = good.map { it.copy(gamma = null) }

        assertThat(GexCalculator.compute(good, 100.0, base, expiry).official).isTrue()
        assertThat(GexCalculator.compute(thin, 100.0, base, expiry).official).isFalse()
        assertThat(GexCalculator.compute(bad, 100.0, base, expiry).official).isFalse()
    }

    @Test
    fun `PCR 백분위는 관측이 252개 미만이면 데이터 부족이다`() {
        assertThat(PcrCalculator.percentile(1.0, List(251) { 0.5 })).isNull()
        assertThat(PcrCalculator.percentile(1.0, List(252) { if (it < 126) 0.5 else 2.0 })).isEqualTo(50.0)
    }

    @Test
    fun `블랙숄즈 역산은 가격에서 변동성을 되찾는다`() {
        val price = BlackScholes.price(CALL, 100.0, 105.0, 30 / 365.0, 0.04, 0.25)

        assertThat(BlackScholes.impliedVol(CALL, price, 100.0, 105.0, 30 / 365.0, 0.04)).isCloseTo(0.25, within(1e-4))
        assertThat(BlackScholes.price(CALL, 100.0, 100.0, 1.0, 0.0, 0.2)).isCloseTo(7.9656, within(1e-3))
        // 내재가치보다 싼 가격은 역산하지 않는다.
        assertThat(BlackScholes.impliedVol(CALL, 1.0, 150.0, 100.0, 0.1, 0.04)).isNull()
    }

    @Test
    fun `금요 만기와 월간 만기를 고른다`() {
        val monday = LocalDate.of(2026, 11, 2)
        val expiries = setOf(monday, LocalDate.of(2026, 11, 4), LocalDate.of(2026, 11, 6), LocalDate.of(2026, 11, 20), LocalDate.of(2026, 12, 18))

        assertThat(ExpiryPicker.nearest(expiries, base)).isEqualTo(monday)
        assertThat(ExpiryPicker.weekly(expiries, base, monday)).isEqualTo(LocalDate.of(2026, 11, 6))
        assertThat(ExpiryPicker.monthly(expiries, base)).isEqualTo(LocalDate.of(2026, 11, 20))
        // 이번 주 만기가 없는 개별주
        assertThat(ExpiryPicker.weekly(setOf(LocalDate.of(2026, 11, 20)), base, monday)).isNull()
    }

    @Test
    fun `금요일이 휴장이면 그 주 마지막 세션이 주간 목표다`() {
        val calendar = SessionCalendar(
            listOf(LocalDate.of(2027, 3, 22), LocalDate.of(2027, 3, 23), LocalDate.of(2027, 3, 24), LocalDate.of(2027, 3, 25), LocalDate.of(2027, 3, 29)),
        )

        assertThat(calendar.weekEnd(LocalDate.of(2027, 3, 23))).isEqualTo(LocalDate.of(2027, 3, 25))
    }
}
