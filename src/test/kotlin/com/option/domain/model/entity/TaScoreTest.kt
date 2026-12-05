package com.option.domain.model.entity

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.option.domain.market.vo.EventType
import com.option.domain.model.calculator.ta.Bar
import com.option.domain.model.calculator.ta.Grade
import com.option.domain.model.calculator.ta.IndicatorSeries
import com.option.domain.model.calculator.ta.OutsideInputs
import com.option.domain.model.calculator.ta.TaResult
import com.option.domain.model.calculator.ta.TaRules
import com.option.domain.model.calculator.ta.TaScoreCalculator
import com.option.domain.model.calculator.ta.TaSummary
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.LocalDate
import kotlin.math.sin

// jsonb 키에 오타가 나면 조회 때 조용히 null이 되니 저장되는 키를 지표 id와 맞춰 본다
class TaScoreTest {
    private val objectMapper = jacksonObjectMapper()

    @Test
    fun `jsonb 키는 지표 id와 같다`() {
        val bars = (0 until 300).map { i ->
            val close = 100 + 10 * sin(i / 9.0) + i * 0.05
            Bar(LocalDate.of(2025, 1, 1).plusDays(i.toLong()), close, close + 1, close - 1, close, 1000.0 + i % 7 * 100, null)
        }
        val inputs = OutsideInputs(
            maxPain = 110.0, weeklySigma = 3.0, putWall = 105.0, callWall = 120.0, gexPositive = true,
            pcrPercentile = 50.0, ivRank = 30.0, fearGreed = 40.0, breadthPercent = 55.0,
        )
        val result = TaScoreCalculator.score(IndicatorSeries(bars), bars.lastIndex, inputs)
        val row = TaScore.of(1, "SPY", result, inputs, emptyList(), 0)

        for (json in listOf(row.votes, row.values, row.extras)) {
            val keys = objectMapper.readTree(objectMapper.writeValueAsString(json)).fieldNames().asSequence().toList()
            assertThat(keys).containsExactlyInAnyOrderElementsOf(TaRules.INDICATORS)
        }
    }

    @Test
    fun `범주 8값은 같은 id의 열로 가고 일정은 종류 이름 배열로 남는다`() {
        val categories = TaRules.CATEGORIES.mapIndexed { i, id -> id to (if (id == "positioning") null else (i + 1) / 10.0) }.toMap()
        val summary = TaSummary(10.0, 0.4, 4.0, Grade.NEUTRAL, 7, 4, 2, 1, false)
        val result = TaResult(emptyMap(), emptyMap(), emptyMap(), categories, summary)
        val row = TaScore.of(1, "AAPL", result, OutsideInputs(), listOf(EventType.CPI, EventType.EARNINGS), null)

        val columns = listOf(row.trend, row.momentum, row.volatility, row.volume, row.levels, row.positioning, row.options, row.market)
        assertThat(columns).containsExactly(0.1, 0.2, 0.3, 0.4, 0.5, null, 0.7, 0.8)
        assertThat(objectMapper.writeValueAsString(row.events)).isEqualTo("""["CPI","EARNINGS"]""")
    }
}
