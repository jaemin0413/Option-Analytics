package com.option.domain.model.calculator.ta

import com.option.domain.market.entity.StockDaily
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.within
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.LocalDate
import kotlin.math.abs
import kotlin.math.max

class IndicatorSeriesTest {
    // 목업 indicators.ts, model.ts, chart.ts를 같은 봉으로 돌려 뽑은 기대값
    private val golden: List<List<String>> = javaClass.getResource("/ta/indicator-golden.txt")!!.readText()
        .lines()
        .filter { it.isNotBlank() && !it.startsWith("#") }
        .map { it.trim().split(" ") }

    private val bars = rows("bar").map {
        Bar(LocalDate.parse(it[1]), it[2].toDouble(), it[3].toDouble(), it[4].toDouble(), it[5].toDouble(), it[6].toDouble(), null)
    }
    private val full = IndicatorSeries(bars)

    @Test
    fun `지표 시계열이 목업 골든값과 같다`() {
        val series = full.byName()
        assertThat(series.keys).containsExactlyInAnyOrderElementsOf(rows("first").map { it[1] })
        for (row in rows("first")) {
            val first = series.getValue(row[1]).indexOfFirst { it != null }
            assertThat(first).describedAs(row[1]).isEqualTo(row[2].toInt())
        }
        for (row in rows("series")) {
            assertClose(series.getValue(row[1])[row[2].toInt()], number(row[3]), "${row[1]} ${row[2]}")
        }
    }

    @Test
    fun `일목 미래 26칸이 목업 구름과 같다`() {
        assertThat(full.futureSpanA).hasSize(26)
        for (row in rows("future")) {
            val k = row[1].toInt()
            assertClose(full.futureSpanA[k], number(row[2]), "spanA +$k")
            assertClose(full.futureSpanB[k], number(row[3]), "spanB +$k")
        }
    }

    @Test
    fun `일봉 지표 투표가 날짜마다 목업과 같다`() {
        val scores = bars.indices.map { TaScoreCalculator.score(full, it, OutsideInputs()) }
        for (row in rows("votes")) {
            val id = row[1]
            val actual = scores.joinToString("") { code(it.votes.getValue(id)) }
            // 스윙은 ATR이 없는 첫 14봉을 결측으로 정해 목업이 0으로 내는 자리와 다르다
            val expected = if (id == "swing") ".".repeat(14) + row[2].drop(14) else row[2]
            assertThat(actual).describedAs(id).isEqualTo(expected)
        }
        for (row in rows("category")) {
            val actual = scores[row[2].toInt()].categories.getValue(row[1])
            assertClose(actual, number(row[3]), "category ${row[1]} ${row[2]}")
        }
    }

    @Test
    fun `지표 id와 범주가 목업 rules와 같다`() {
        val rules = rows("rule").associate { it[1] to it[2] }
        assertThat(TaRules.CATEGORY_OF.toList()).isEqualTo(rules.toList())
        assertThat(TaRules.CATEGORIES).isEqualTo(rows("categories").single().drop(1))

        val result = TaScoreCalculator.score(full, bars.lastIndex, OutsideInputs())
        assertThat(result.values.keys.toList()).isEqualTo(rules.keys.toList())
        assertThat(result.extras.keys.toList()).isEqualTo(rules.keys.toList())
        assertThat(result.votes.keys.toList()).isEqualTo(rules.keys.toList())
        assertThat(result.categories.keys.toList()).isEqualTo(TaRules.CATEGORIES)
    }

    @Test
    fun `미래 봉을 붙여도 과거 값과 투표가 안 변한다`() {
        val series = full.byName()
        for (k in listOf(1, 2, 14, 15, 20, 27, 52, 78, 139, 140, 200, 253, 300)) {
            val prefix = IndicatorSeries(bars.take(k))
            for ((name, values) in prefix.byName()) {
                assertThat(values).describedAs("$name 앞 ${k}봉").isEqualTo(series.getValue(name).take(k))
            }
            // 미래 구름은 전체로 계산한 그 자리 선행 스팬과 같다
            val ahead = minOf(26, bars.size - k)
            assertThat(prefix.futureSpanA.take(ahead)).isEqualTo(full.spanA.subList(k, k + ahead))
            assertThat(prefix.futureSpanB.take(ahead)).isEqualTo(full.spanB.subList(k, k + ahead))

            val before = TaScoreCalculator.score(prefix, k - 1, OutsideInputs())
            val after = TaScoreCalculator.score(full, k - 1, OutsideInputs())
            assertThat(before).describedAs("투표 앞 ${k}봉").isEqualTo(after)
        }
    }

    @Test
    fun `최소 봉 수가 한 봉 모자라면 그 지표만 결측이고 딱 차면 값이 있다`() {
        val minimum = mapOf("ma" to 200, "ichimoku" to 78, "highlow" to 253, "squeeze" to 140, "swing" to 15)
        for ((id, count) in minimum) {
            val short = TaScoreCalculator.score(IndicatorSeries(bars.take(count - 1)), count - 2, OutsideInputs())
            val enough = TaScoreCalculator.score(IndicatorSeries(bars.take(count)), count - 1, OutsideInputs())
            assertThat(short.votes[id]).describedAs("$id ${count - 1}봉").isNull()
            assertThat(enough.votes[id]).describedAs("$id ${count}봉").isNotNull()
            // 스퀴즈는 경계도 같이 저장한다
            if (id == "squeeze") {
                assertThat(short.extras["squeeze"]).isNull()
                assertThat(enough.extras["squeeze"]).isNotNull()
            }
            // 다른 지표는 그대로 낸다
            assertThat(short.votes["stochastic"]).isNotNull()
        }
    }

    @Test
    fun `분할 종목도 수정 일봉으로 바꾸면 분할일에 ATR VWAP OBV가 안 튄다`() {
        // 30번째 봉에 2대1 분할. 수정 종가는 하루 0.5씩 오르고, 분할 전 원값은 가격이 두 배이고 거래량이 절반이다
        val split = 30
        val rows = (0 until 40).map { k ->
            val close = 100 + k * 0.5
            val factor = if (k < split) 2.0 else 1.0
            StockDaily(
                symbol = "AAA", sessionDate = LocalDate.of(2026, 1, 1).plusDays(k.toLong()), feed = "sip",
                openPrice = close * factor, highPrice = (close + 1) * factor, lowPrice = (close - 1) * factor,
                closeRaw = close * factor, closeAdj = close, volume = (2000 / factor).toLong(), tradeCount = null,
                vwap = close * factor, volumeAdj = 2000, receivedAt = Instant.EPOCH,
            )
        }
        val adjusted = IndicatorSeries(rows.map { Bar.of(it) })
        val raw = IndicatorSeries(
            rows.map { Bar(it.sessionDate, it.openPrice, it.highPrice, it.lowPrice, it.closeRaw, it.volume.toDouble(), it.vwap) },
        )

        // 원값은 오르는 날인데도 분할일에 VWAP과 OBV가 떨어지고 ATR은 두 배 넘게 뛴다
        assertThat(raw.atr[split]!!).isGreaterThan(raw.atr[split - 1]!! * 2)
        assertThat(raw.vwap[split]!!).isLessThan(raw.vwap[split - 1]!!)
        assertThat(raw.obv[split]!!).isLessThan(raw.obv[split - 1]!!)

        // 수정 일봉은 분할 앞뒤로 매일 같은 폭으로 움직인다
        for (i in split - 5..split + 5) {
            assertThat(adjusted.atr[i]!!).describedAs("ATR $i").isCloseTo(2.0, within(1e-9))
            assertThat(adjusted.vwap[i]!! - adjusted.vwap[i - 1]!!).describedAs("VWAP $i").isCloseTo(0.5, within(1e-9))
            assertThat(adjusted.obv[i]!! - adjusted.obv[i - 1]!!).describedAs("OBV $i").isEqualTo(2000.0)
        }
    }

    @Test
    fun `거래량이 빈 봉이 하나라도 있으면 거래량 지표 6개를 모두 결측으로 둔다`() {
        val missing = bars.mapIndexed { i, bar -> if (i == 3) bar.copy(volume = null) else bar }
        val series = IndicatorSeries(missing)
        val result = TaScoreCalculator.score(series, missing.lastIndex, OutsideInputs())

        for (id in listOf("obv", "vr", "cmf", "relativeVolume", "vwap", "mfi")) {
            assertThat(result.values[id]).describedAs(id).isNull()
            assertThat(result.votes[id]).describedAs(id).isNull()
        }
        assertThat(result.categories["volume"]).isNull()
        assertThat(series.obvMa).containsOnlyNulls()
        // 다른 지표는 그대로 낸다
        assertThat(result.votes["rsi"]).isNotNull()
        assertThat(result.categories["trend"]).isNotNull()
    }

    @Test
    fun `SMA와 Wilder RSI 예제`() {
        assertThat(sma(listOf(1.0, 2.0, 3.0, 4.0, 5.0), 3)).containsExactly(null, null, 2.0, 3.0, 4.0)
        assertThat(wilderRsi(listOf(1.0, 2.0, 3.0, 4.0, 5.0), 3)).containsExactly(null, null, null, 100.0, 100.0)
        assertThat(wilderRsi(listOf(5.0, 4.0, 3.0, 2.0, 1.0), 3)).containsExactly(null, null, null, 0.0, 0.0)
        assertThat(wilderRsi(listOf(1.0, 1.0, 1.0, 1.0), 3)).containsExactly(null, null, null, 50.0)

        val known = listOf(
            44.34, 44.09, 44.15, 43.61, 44.33, 44.83, 45.10, 45.42,
            45.84, 46.08, 45.89, 46.03, 45.61, 46.28, 46.28,
        )
        assertThat(abs(wilderRsi(known)[14]!! - 70.464135)).isLessThan(0.00001)
    }

    private fun rows(kind: String) = golden.filter { it[0] == kind }

    private fun number(text: String): Double? = if (text == "null") null else text.toDouble()

    private fun code(vote: Double?): String = when (vote) {
        null -> "."
        1.0 -> "+"
        0.5 -> "p"
        0.0 -> "0"
        -0.5 -> "m"
        -1.0 -> "-"
        else -> "?"
    }

    // 1e-9 안, OBV처럼 큰 값은 상대 오차로 본다
    private fun assertClose(actual: Double?, expected: Double?, label: String) {
        if (expected == null) {
            assertThat(actual).describedAs(label).isNull()
            return
        }
        assertThat(actual).describedAs(label).isNotNull()
        assertThat(abs(actual!! - expected)).describedAs(label).isLessThanOrEqualTo(1e-9 * max(1.0, abs(expected)))
    }
}
