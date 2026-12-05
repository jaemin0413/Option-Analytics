package com.option.domain.model.service

import com.option.domain.market.util.SessionCalendar
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.LocalDate

class ForwardReturnComputeTest {
    @Test
    fun `1, 5, 20일 뒤 수익률을 구하고 끝부분은 null이다`() {
        val start = LocalDate.of(2026, 1, 1)
        // 종가가 100, 101, 102, ... 25개
        val bars = (0 until 25).map { start.plusDays(it.toLong()) to 100.0 + it }
        val rows = ForwardReturnService.compute("AAA", bars, SessionCalendar(bars.map { it.first }))

        assertThat(rows).hasSize(25)
        assertThat(rows[0].r1).isEqualTo(101.0 / 100 - 1)
        assertThat(rows[0].r5).isEqualTo(105.0 / 100 - 1)
        assertThat(rows[0].r20).isEqualTo(120.0 / 100 - 1)
        assertThat(rows[4].r20).isEqualTo(124.0 / 104 - 1)
        assertThat(rows[5].r20).isNull()
        assertThat(rows[19].r5).isEqualTo(124.0 / 119 - 1)
        assertThat(rows[20].r5).isNull()
        assertThat(rows[24].r1).isNull()
        assertThat(rows[23].r1).isNotNull()
    }

    @Test
    fun `빈 봉이 있으면 그 날을 가리키는 수익률은 null이고 먼 수익률은 행이 아니라 거래일로 센다`() {
        val mon = LocalDate.of(2026, 1, 5)
        // 월요일부터 거래일 30개, 종가는 100부터 하루씩 오르고 화요일 봉만 없다
        val sessions = generateSequence(mon) { it.plusDays(1) }.filter { it.dayOfWeek.value <= 5 }.take(30).toList()
        val bars = sessions.withIndex().filter { it.value != mon.plusDays(1) }.map { it.value to 100.0 + it.index }
        val rows = ForwardReturnService.compute("AAA", bars, SessionCalendar(sessions))

        assertThat(rows[0].r1).isNull()
        // 월요일 기준 5거래일 뒤는 다음 주 월요일이다. 행으로 세면 하루 어긋난다
        assertThat(rows[0].r5).isEqualTo(105.0 / 100 - 1)
        assertThat(rows[0].r20).isEqualTo(120.0 / 100 - 1)
    }
}
