package com.option.domain.model.service

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.LocalDate

class ForwardReturnComputeTest {
    @Test
    fun `1, 5, 20일 뒤 수익률을 구하고 끝부분은 null이다`() {
        val start = LocalDate.of(2026, 1, 1)
        // 종가가 100, 101, 102, ... 25개
        val bars = (0 until 25).map { start.plusDays(it.toLong()) to 100.0 + it }
        val rows = ForwardReturnService.compute("AAA", bars)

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
}
