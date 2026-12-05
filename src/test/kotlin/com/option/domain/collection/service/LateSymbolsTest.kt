package com.option.domain.collection.service

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.LocalDate

class LateSymbolsTest {
    private val base = LocalDate.of(2022, 12, 5)

    @Test
    fun `첫 봉이 기준보다 일주일 넘게 늦은 종목만 고른다`() {
        val firstDates = mapOf(
            "SPY" to base,
            "AAA" to base.plusDays(4),
            "NEW" to base.plusDays(400),
        )
        val late = StockBarCollector.lateSymbols(listOf("SPY", "AAA", "NEW", "NONE"), firstDates)
        assertThat(late).containsExactly("NEW")
    }

    @Test
    fun `저장된 봉이 없으면 빈 목록`() {
        assertThat(StockBarCollector.lateSymbols(listOf("A"), emptyMap())).isEmpty()
    }
}
