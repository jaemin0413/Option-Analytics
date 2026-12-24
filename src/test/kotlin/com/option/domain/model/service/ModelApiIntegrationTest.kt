package com.option.domain.model.service

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.option.domain.market.entity.EventCalendar
import com.option.domain.market.entity.Instrument
import com.option.domain.market.entity.MacroDaily
import com.option.domain.market.entity.MarketSession
import com.option.domain.market.entity.OptionDaily
import com.option.domain.market.entity.StockDaily
import com.option.domain.market.repository.EventCalendarRepository
import com.option.domain.market.repository.InstrumentRepository
import com.option.domain.market.repository.MacroDailyRepository
import com.option.domain.market.repository.MarketSessionRepository
import com.option.domain.market.repository.OptionDailyBatchRepository
import com.option.domain.market.repository.StockDailyBatchRepository
import com.option.domain.market.util.MarketTime
import com.option.domain.market.vo.EventType
import com.option.domain.market.vo.Feeds
import com.option.domain.market.vo.MacroSeries
import com.option.domain.market.vo.OptionType
import com.option.domain.market.vo.SymbolGroup
import com.option.domain.model.calculator.RiskCalculator
import com.option.domain.model.calculator.RiskLevel
import com.option.domain.model.calculator.ta.Grade
import com.option.domain.model.calculator.ta.OutsideInputs
import com.option.domain.model.calculator.ta.TaRules
import com.option.domain.model.calculator.ta.TaScoreCalculator
import com.option.domain.model.entity.ForwardReturn
import com.option.domain.model.entity.MarketRisk
import com.option.domain.model.entity.Publication
import com.option.domain.model.entity.TaScore
import com.option.domain.model.entity.TickerDailyMetric
import com.option.domain.model.repository.ForwardReturnBatchRepository
import com.option.domain.model.repository.MarketRiskRepository
import com.option.domain.model.repository.PublicationRepository
import com.option.domain.model.repository.TaScoreBatchRepository
import com.option.domain.model.repository.TickerDailyMetricRepository
import com.option.domain.model.vo.PublicationStatus
import com.option.domain.model.vo.RiskIndicator
import com.option.support.IntegrationTest
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.within
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import kotlin.random.Random

class ModelApiIntegrationTest : IntegrationTest() {
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var mockMvc: MockMvc
    @Autowired lateinit var objectMapper: ObjectMapper
    @Autowired lateinit var sessions: MarketSessionRepository
    @Autowired lateinit var instruments: InstrumentRepository
    @Autowired lateinit var publications: PublicationRepository
    @Autowired lateinit var taScores: TaScoreBatchRepository
    @Autowired lateinit var metrics: TickerDailyMetricRepository
    @Autowired lateinit var risks: MarketRiskRepository
    @Autowired lateinit var macros: MacroDailyRepository
    @Autowired lateinit var events: EventCalendarRepository
    @Autowired lateinit var forwardReturns: ForwardReturnBatchRepository
    @Autowired lateinit var stockBars: StockDailyBatchRepository
    @Autowired lateinit var options: OptionDailyBatchRepository
    @Autowired lateinit var taSeriesService: TaSeriesService

    // 평일 460일. 마지막 공개 발표 기준일은 days[420]이고 그 뒤는 일목 미래 구름과 일정 창에 쓴다
    private val days = generateSequence(LocalDate.of(2025, 1, 6)) { it.plusDays(1) }.filter { it.dayOfWeek.value <= 5 }.take(460).toList()
    private val base = days[420]
    private val prior = days[419]

    @BeforeEach
    fun clean() {
        jdbc.execute(
            """
            TRUNCATE market_session, instrument, stock_daily, option_daily, publication, ta_score, ticker_daily_metric,
                     market_risk, macro_daily, event_calendar, forward_return RESTART IDENTITY CASCADE
            """,
        )
        sessions.saveAll(
            days.map {
                MarketSession(it, it.atTime(LocalTime.of(9, 30)).atZone(MarketTime.ET).toInstant(), it.atTime(LocalTime.of(16, 0)).atZone(MarketTime.ET).toInstant())
            },
        )
        val groups = mapOf(
            "SPY" to SymbolGroup.INDEX_ETF, "QQQ" to SymbolGroup.INDEX_ETF, "XLK" to SymbolGroup.SECTOR_ETF,
            "AAA" to SymbolGroup.STOCK, "BBB" to SymbolGroup.STOCK, "CCC" to SymbolGroup.STOCK, "DDD" to SymbolGroup.STOCK,
        )
        instruments.saveAll(
            groups.map { (symbol, group) -> Instrument(symbol = symbol, name = "$symbol Inc.", symbolGroup = group, inSp500 = group == SymbolGroup.STOCK, asOfDate = base) },
        )
    }

    private fun publish(session: LocalDate, status: PublicationStatus = PublicationStatus.PUBLISHED): Long =
        publications.save(Publication(sessionDate = session, modelVersion = "composite-v1", status = status, publishedAt = Instant.EPOCH)).publicationId!!

    private fun row(publicationId: Long, symbol: String, grade: Grade, score: Double, values: Map<String, Double?> = emptyMap(),
        trend: Double? = 0.6, split: Boolean = false,
    ) = TaScore(
        publicationId = publicationId, symbol = symbol, score = score, rawScore = score, factor = 1.0, grade = grade,
        validCount = 8, upCount = 3, neutralCount = 4, downCount = 1, split = split, rulesVersion = TaRules.RULES_VERSION, calibVersion = "calib-v1",
        trend = trend, momentum = 0.1667, volatility = 0.0, volume = 0.25, levels = 0.0, positioning = null, options = 0.0, market = 0.0,
        events = listOf(EventType.JOBS), wallPublicationId = null, wallPut = null, wallCall = null,
        votes = emptyMap(), values = values, extras = emptyMap(),
    )

    private fun bar(symbol: String, day: LocalDate, close: Double, volume: Long) = StockDaily(
        symbol = symbol, sessionDate = day, feed = Feeds.SIP, openPrice = close * 0.995, highPrice = close * 1.01, lowPrice = close * 0.985,
        closeRaw = close, closeAdj = close, volume = volume, tradeCount = null, vwap = null, volumeAdj = volume, receivedAt = Instant.EPOCH,
    )

    private fun metric(publicationId: Long, symbol: String, baseClose: Double) = TickerDailyMetric(
        publicationId = publicationId, symbol = symbol, baseSession = base, targetSession = days[421], weekTargetSession = days[424], baseClose = baseClose,
    )

    private fun data(path: String): JsonNode =
        objectMapper.readTree(mockMvc.get(path).andExpect { status { isOk() } }.andReturn().response.contentAsString)["data"]

    // 한 번 데운 뒤 잰다
    private fun timed(path: String): JsonNode {
        data(path)
        val start = System.nanoTime()
        val result = data(path)
        println("응답 시간 $path ${(System.nanoTime() - start) / 1_000_000}ms")
        return result
    }

    private fun notFound(path: String, code: String) {
        mockMvc.get(path).andExpect { status { isNotFound() }; jsonPath("$.error.code") { value(code) } }
    }

    private fun keys(node: JsonNode): Set<String> = node.fieldNames().asSequence().toSet()

    private val summaryKeys = setOf(
        "symbol", "name", "group", "close", "grade", "score", "raw", "factor", "valid", "up", "neutral", "down", "split", "calibration", "events", "categories",
    )

    @Test
    fun `공개 발표가 없으면 오늘 시장 종목 차트 목록이 404 M001이고 검색은 된다`() {
        publish(base, PublicationStatus.BACKFILL)
        listOf("/api/dashboard", "/api/tickers/AAA", "/api/tickers/AAA/chart", "/api/tickers", "/api/tickers/screener").forEach { notFound(it, "M001") }
        assertThat(data("/api/tickers?q=a").map { it["symbol"].asText() }).containsExactly("AAA")
    }

    @Test
    fun `없는 종목은 상세와 차트가 404 M003이다`() {
        val id = publish(base)
        taScores.insertAll(listOf(row(id, "AAA", Grade.UP, 7.0)))
        notFound("/api/tickers/ZZZ", "M003")
        notFound("/api/tickers/zzz/chart", "M003")
        notFound("/api/tickers/BBB", "M003")
    }

    @Test
    fun `오늘 미결제약정이 모두 비면 오늘 계약을 두고 직전 세션의 같은 계약 값을 채운다`() {
        val id = publish(base)
        taScores.insertAll(listOf(row(id, "AAA", Grade.UP, 7.0)))
        val expiry = days[424]
        metrics.save(
            TickerDailyMetric(
                publicationId = id, symbol = "AAA", baseSession = base, targetSession = days[421], weekTargetSession = days[424],
                baseClose = 100.0, weekWidth = 2.0, maxpainExpiry = expiry, maxpainStrike = 100.0,
            ),
        )
        options.insertAll(
            listOf(
                option(100.0, OptionType.PUT, expiry, null), option(100.0, OptionType.CALL, expiry, null), option(101.0, OptionType.PUT, expiry, null),
                option(100.0, OptionType.PUT, expiry, 300, prior), option(100.0, OptionType.CALL, expiry, 200, prior), option(99.0, OptionType.PUT, expiry, 70, prior),
            ),
        )
        val strikes = data("/api/tickers/AAA")["options"]["strikes"]
        // 직전 세션에만 있던 99는 나오지 않고 직전에 없던 101은 0이다
        assertThat(strikes.map { it["strike"].asDouble() }).containsExactly(101.0, 100.0)
        assertThat(strikes.map { it["put"].asLong() }).containsExactly(0L, 300L)
        assertThat(strikes[1]["call"].asLong()).isEqualTo(200)
    }

    @Test
    fun `이번 주 만기가 없으면 월물 값을 MONTHLY로 주고 직전 세션에서 채운 미결제약정 20개로 맥스페인을 낸다`() {
        val id = publish(base)
        taScores.insertAll(listOf(row(id, "AAA", Grade.UP, 7.0)))
        val expiry = days[440]
        metrics.save(monthlyOnly(id, expiry))
        options.insertAll(monthlyContracts(expiry, null) + monthlyContracts(expiry, 20, prior))

        val option = data("/api/tickers/AAA")["options"]

        assertThat(option["expiryType"].asText()).isEqualTo("MONTHLY")
        assertThat(option["strikesExpiry"].asText()).isEqualTo(expiry.toString())
        assertThat(listOf("put", "pain", "call", "gex").map { option[it].asDouble() }).containsExactly(80.0, 110.0, 120.0, 2.0e8)
        listOf("sigma", "low", "high").forEach { assertThat(option[it].isNull).describedAs(it).isTrue() }
        // 주간 RV 폭 3의 ±6 안과 벽, 맥스페인. 130은 빠진다
        assertThat(option["strikes"].map { it["strike"].asDouble() }).containsExactly(120.0, 110.0, 102.0, 101.0, 100.0, 99.0, 98.0, 97.0, 96.0, 80.0)
        assertThat(option["strikes"][1]["put"].asLong()).isEqualTo(10)
    }

    @Test
    fun `월물의 미결제약정 있는 계약이 20개 미만이면 맥스페인만 비고 행사가에도 넣지 않는다`() {
        val id = publish(base)
        taScores.insertAll(listOf(row(id, "AAA", Grade.UP, 7.0)))
        val expiry = days[440]
        metrics.save(monthlyOnly(id, expiry))
        options.insertAll(monthlyContracts(expiry, 19))

        val option = data("/api/tickers/AAA")["options"]

        assertThat(option["pain"].isNull).isTrue()
        assertThat(listOf("put", "call", "gex").map { option[it].asDouble() }).containsExactly(80.0, 120.0, 2.0e8)
        assertThat(option["expiryType"].asText()).isEqualTo("MONTHLY")
        assertThat(option["strikes"].map { it["strike"].asDouble() }).containsExactly(120.0, 102.0, 101.0, 100.0, 99.0, 98.0, 97.0, 96.0, 80.0)
    }

    @Test
    fun `주간과 월물 만기가 모두 없으면 만기와 값이 null이고 행사가는 비어 있다`() {
        val id = publish(base)
        taScores.insertAll(listOf(row(id, "AAA", Grade.UP, 7.0)))
        metrics.save(metric(id, "AAA", 100.0))
        options.insertAll(listOf(option(100.0, OptionType.PUT, days[440], 10)))

        val option = data("/api/tickers/AAA")["options"]

        listOf("expiryType", "strikesExpiry", "put", "pain", "call", "gex").forEach { assertThat(option[it].isNull).describedAs(it).isTrue() }
        assertThat(option["strikes"]).isEmpty()
    }

    @Test
    fun `주간 만기가 있으면 일부 값이 비어도 월물 값으로 채우지 않는다`() {
        val id = publish(base)
        taScores.insertAll(listOf(row(id, "AAA", Grade.UP, 7.0)))
        val weekly = days[424]
        val monthly = days[440]
        metrics.save(
            TickerDailyMetric(
                publicationId = id, symbol = "AAA", baseSession = base, targetSession = days[421], weekTargetSession = days[424], baseClose = 100.0,
                weekRvWidth = 3.0, maxpainExpiry = weekly, putWallStrike = 99.0, monthlyExpiry = monthly, monthlyMaxpainStrike = 110.0,
                monthlyPutWallStrike = 80.0, monthlyCallWallStrike = 120.0, gexMonthly = 2.0e8,
            ),
        )
        options.insertAll(listOf(option(99.0, OptionType.PUT, weekly, 5)) + monthlyContracts(monthly, 20))

        val option = data("/api/tickers/AAA")["options"]

        assertThat(option["expiryType"].asText()).isEqualTo("WEEKLY")
        assertThat(option["strikesExpiry"].asText()).isEqualTo(weekly.toString())
        assertThat(option["put"].asDouble()).isEqualTo(99.0)
        listOf("pain", "call", "gex").forEach { assertThat(option[it].isNull).describedAs(it).isTrue() }
        assertThat(option["strikes"].map { it["strike"].asDouble() }).containsExactly(99.0)
    }

    @Test
    fun `기준일 봉이 없는 종목은 차트가 404 M003이다`() {
        // 기준일 전날까지만 봉이 있다
        stockBars.insertAll(days.take(420).map { bar("AAA", it, 100.0, 1_000_000) })
        taScores.insertAll(listOf(row(publish(base), "AAA", Grade.UP, 7.0)))
        notFound("/api/tickers/AAA/chart", "M003")
    }

    @Test
    fun `오늘 시장 응답은 계약과 같은 키를 갖고 등급 변화는 바뀐 종목만 점수 변화가 큰 순이다`() {
        val five = publish(days[415])
        val before = publish(prior)
        val today = publish(base)
        taScores.insertAll(listOf(row(five, "SPY", Grade.NEUTRAL, 2.31)))
        taScores.insertAll(
            listOf(
                row(before, "SPY", Grade.UP, 7.9), row(before, "QQQ", Grade.NEUTRAL, 2.0), row(before, "AAA", Grade.NEUTRAL, 0.5),
                row(before, "BBB", Grade.UP, 10.0), row(before, "DDD", Grade.DOWN, -6.5),
            ),
        )
        taScores.insertAll(
            listOf(
                row(today, "SPY", Grade.UP, 7.67), row(today, "QQQ", Grade.DOWN, -8.0), row(today, "XLK", Grade.UP, 18.83),
                row(today, "AAA", Grade.UP, 6.17), row(today, "BBB", Grade.UP, 12.0), row(today, "CCC", Grade.STRONG_UP, 20.0),
                row(today, "DDD", Grade.NEUTRAL, 1.0),
            ),
        )
        metrics.save(TickerDailyMetric(publicationId = today, symbol = "SPY", baseSession = base, targetSession = days[421], weekTargetSession = days[424], baseClose = 732.92))
        forwardReturns.insertAll(
            listOf(
                ForwardReturn(symbol = "SPY", baseSession = days[415], r1 = 0.001, r5 = 0.0112, r20 = null),
                ForwardReturn(symbol = "SPY", baseSession = prior, r1 = 0.0039, r5 = null, r20 = null),
            ),
        )
        macros.saveAll(
            listOf(
                // 저장한 CNN 글자가 값에서 낸 구간인 FEAR보다 먼저다
                MacroDaily(series = MacroSeries.CNN_FEAR_GREED, obsDate = base, value = 34.86, provider = "cnn", receivedAt = Instant.EPOCH, rating = "neutral"),
                MacroDaily(series = MacroSeries.CNN_FEAR_GREED, obsDate = days[421], value = 60.0, provider = "cnn", receivedAt = Instant.EPOCH),
            ),
        )
        events.saveAll(
            listOf(
                EventCalendar(eventDate = base, eventType = EventType.CPI, symbol = "", title = "CPI", source = "test"),
                EventCalendar(eventDate = days[422], eventType = EventType.JOBS, symbol = "", title = "Employment Situation", source = "test"),
                EventCalendar(eventDate = days[421], eventType = EventType.EARNINGS, symbol = "AAA", title = null, source = "test"),
                EventCalendar(eventDate = days[430], eventType = EventType.FOMC, symbol = "", title = "FOMC", source = "test"),
            ),
        )
        risks.save(
            MarketRisk(
                publicationId = today, score = 0.83, level = RiskLevel.NORMAL, volatility = 0.67, credit = 1.0, version = "risk-v1",
                indicators = listOf(RiskIndicator("vix", 19.26, 1, base), RiskIndicator("term", 0.927, 1, base)),
                reference = listOf(RiskIndicator("ccc", 1353.0, null, base), RiskIndicator("nfci", -0.41, null, days[416])),
            ),
        )
        // 폭 카드는 발표 때 센 수를 읽는다. 일봉이 없어도 저장한 수가 나온다
        jdbc.update("UPDATE publication SET breadth_above = 300, breadth_counted = 400 WHERE publication_id = ?", today)

        val dashboard = timed("/api/dashboard")

        assertThat(keys(dashboard)).containsExactlyInAnyOrder("publication", "indices", "sectors", "changes", "changesSince", "results", "sentiment", "breadth", "events", "risk")
        val publication = dashboard["publication"]
        assertThat(keys(publication)).containsExactlyInAnyOrder(
            "publicationId", "baseSession", "targetSession", "targetSession5", "publishedAt", "nextPublishAt", "modelVersion",
        )
        assertThat(publication["baseSession"].asText()).isEqualTo(base.toString())
        assertThat(publication["targetSession"].asText()).isEqualTo(days[421].toString())
        assertThat(publication["targetSession5"].asText()).isEqualTo(days[425].toString())
        assertThat(Instant.parse(publication["nextPublishAt"].asText()))
            .isEqualTo(days[422].atTime(LocalTime.of(21, 0)).atZone(MarketTime.KST).toInstant())

        assertThat(dashboard["indices"].map { it["symbol"].asText() }).containsExactly("SPY", "QQQ")
        assertThat(dashboard["sectors"].map { it["symbol"].asText() }).containsExactly("XLK")
        val spy = dashboard["indices"][0]
        assertThat(keys(spy)).isEqualTo(summaryKeys)
        assertThat(spy["close"].asDouble()).isEqualTo(732.92)
        assertThat(spy["group"].asText()).isEqualTo("INDEX_ETF")
        assertThat(spy["categories"].map { it["id"].asText() }).containsExactlyElementsOf(TaRules.CATEGORIES)
        assertThat(keys(spy["categories"][0])).containsExactlyInAnyOrder("id", "value")
        assertThat(spy["categories"][5]["value"].isNull).isTrue()
        assertThat(dashboard["indices"][1]["close"].isNull).isTrue()

        // CCC와 XLK는 직전 행이 없고 SPY와 BBB는 등급이 그대로다
        val changes = dashboard["changes"]
        assertThat(changes.map { it["symbol"].asText() }).containsExactly("QQQ", "DDD", "AAA")
        assertThat(dashboard["changesSince"].asText()).isEqualTo(prior.toString())
        assertThat(keys(changes[0])).containsExactlyInAnyOrder("symbol", "name", "group", "prior", "current")
        assertThat(keys(changes[0]["prior"])).containsExactlyInAnyOrder("grade", "score", "categories")
        assertThat(changes[0]["prior"]["grade"].asText()).isEqualTo("NEUTRAL")
        assertThat(changes[0]["current"]["grade"].asText()).isEqualTo("DOWN")

        val results = dashboard["results"]
        assertThat(results.map { it["horizon"].asInt() }).containsExactly(1, 5)
        assertThat(keys(results[0])).containsExactlyInAnyOrder("horizon", "baseSession", "targetSession", "grade", "score", "actualReturn", "outcome")
        assertThat(results[0]["baseSession"].asText()).isEqualTo(prior.toString())
        assertThat(results[0]["actualReturn"].asDouble()).isCloseTo(0.39, within(1e-9))
        assertThat(results[0]["outcome"].asText()).isEqualTo("HIT")
        assertThat(results[1]["baseSession"].asText()).isEqualTo(days[415].toString())
        assertThat(results[1]["targetSession"].asText()).isEqualTo(base.toString())
        assertThat(results[1]["outcome"].asText()).isEqualTo("NEUTRAL")

        val sentiment = dashboard["sentiment"]
        assertThat(keys(sentiment)).containsExactlyInAnyOrder("value", "date", "rating")
        assertThat(sentiment["value"].asDouble()).isEqualTo(34.86)
        assertThat(sentiment["date"].asText()).isEqualTo(base.toString())
        assertThat(sentiment["rating"].asText()).isEqualTo("NEUTRAL")

        val breadth = dashboard["breadth"]
        assertThat(keys(breadth)).containsExactlyInAnyOrder("value", "above", "available", "date")
        assertThat(breadth["value"].asDouble()).isEqualTo(75.0)
        assertThat(breadth["above"].asInt()).isEqualTo(300)
        assertThat(breadth["available"].asInt()).isEqualTo(400)

        // 기준일 당일 CPI, 창 밖 FOMC, 종목 실적은 빠진다
        val schedule = dashboard["events"]
        assertThat(schedule.map { it["type"].asText() }).containsExactly("JOBS")
        assertThat(keys(schedule[0])).containsExactlyInAnyOrder("date", "type", "symbol", "title")
        assertThat(schedule[0]["symbol"].isNull).isTrue()

        val risk = dashboard["risk"]
        assertThat(keys(risk)).containsExactlyInAnyOrder("date", "version", "stage", "score", "groups", "indicators", "reference")
        assertThat(risk["stage"].asInt()).isEqualTo(1)
        assertThat(keys(risk["groups"])).containsExactlyInAnyOrder("volatility", "credit")
        assertThat(keys(risk["groups"]["volatility"])).containsExactlyInAnyOrder("score", "stage")
        assertThat(risk["groups"]["volatility"]["stage"].asInt()).isEqualTo(0)
        assertThat(risk["groups"]["credit"]["stage"].asInt()).isEqualTo(1)
        assertThat(keys(risk["indicators"][0])).containsExactlyInAnyOrder("id", "value", "stage", "date")
        assertThat(keys(risk["reference"][0])).containsExactlyInAnyOrder("id", "value", "date")
        assertThat(risk["reference"][1]["date"].asText()).isEqualTo(days[416].toString())
    }

    @Test
    fun `결과 카드는 기준일 다음 세션이 채점되면 대상 세션이 발표 기준일보다 뒤가 된다`() {
        val before = publish(prior)
        val today = publish(base)
        taScores.insertAll(listOf(row(before, "SPY", Grade.UP, 7.9), row(today, "SPY", Grade.UP, 7.67)))
        forwardReturns.insertAll(listOf(ForwardReturn(symbol = "SPY", baseSession = prior, r1 = 0.0039, r5 = null, r20 = null)))

        // 발표 직후. 가장 최근 채점은 어제 판단이라 대상 세션이 기준일과 같아 카드가 안 보인다
        val waitingDashboard = data("/api/dashboard")
        // 폭 열이 빈 발표는 다시 세지 않고 비워 보낸다
        assertThat(waitingDashboard["breadth"].isNull).isTrue()
        // 위험도 행이 없으면 자료 없음 줄 15개를 준다
        val risk = waitingDashboard["risk"]
        assertThat(risk["stage"].isNull).isTrue()
        assertThat(risk["indicators"].map { it["id"].asText() }).containsExactlyElementsOf(RiskCalculator.SCORED_IDS)
        assertThat(risk["reference"].map { it["id"].asText() }).containsExactlyElementsOf(RiskCalculator.REFERENCE_IDS)
        assertThat((risk["indicators"].toList() + risk["reference"].toList()).all { it["value"].isNull }).isTrue()
        val waiting = waitingDashboard["results"]
        assertThat(waiting.map { it["horizon"].asInt() }).containsExactly(1)
        assertThat(waiting[0]["targetSession"].asText()).isEqualTo(base.toString())

        // 다음 세션 마감 뒤 채점이 끝나면 오늘 판단이 대상 세션 다음 거래일로 보인다
        forwardReturns.insertAll(listOf(ForwardReturn(symbol = "SPY", baseSession = base, r1 = -0.002, r5 = null, r20 = null)))
        val scored = data("/api/dashboard")["results"][0]
        assertThat(scored["baseSession"].asText()).isEqualTo(base.toString())
        assertThat(LocalDate.parse(scored["targetSession"].asText())).isAfter(base)
        assertThat(scored["outcome"].asText()).isEqualTo("MISS")
    }

    @Test
    fun `차트 마지막 선 값은 그날 저장한 점수 행 값과 같고 상세와 차트는 계약 모양이다`() {
        val random = Random(7)
        var close = 100.0
        stockBars.insertAll(
            days.take(421).map { day ->
                close *= 1 + random.nextDouble(-0.015, 0.016)
                bar("AAA", day, close, random.nextLong(500_000, 2_000_000))
            },
        )
        val b417 = publish(days[417], PublicationStatus.BACKFILL)
        val before = publish(prior)
        val bPrior = publish(prior, PublicationStatus.BACKFILL)
        val today = publish(base)
        taScores.insertAll(
            listOf(
                row(b417, "AAA", Grade.NEUTRAL, 4.2, mapOf("pcr" to 61.0, "iv" to null)),
                row(before, "AAA", Grade.UP, 7.9, mapOf("pcr" to 55.0, "iv" to 36.0)),
                row(bPrior, "AAA", Grade.DOWN, -7.0),
            ),
        )
        // 발표 계산과 같은 길로 저장할 행을 만든다
        val series = taSeriesService.series("AAA", base)!!
        val inputs = OutsideInputs(pcrPercentile = 52.0, ivRank = 34.0, fearGreed = 34.86, breadthPercent = 54.2)
        val result = TaScoreCalculator.score(series, series.bars.lastIndex, inputs)
        taScores.insertAll(listOf(TaScore.of(today, "AAA", result, inputs, emptyList(), null)))

        // 현재가 ±2σ, 여기서는 RV 폭이 아니라 IV 폭으로 ±4 안 행사가와 범위 밖 벽 둘이 나오고 범위 밖이고 벽도 아닌 ±6은 빠진다
        val center = Math.round(close).toDouble()
        val expiry = days[424]
        metrics.save(
            TickerDailyMetric(
                publicationId = today, symbol = "AAA", baseSession = base, targetSession = days[421], weekTargetSession = days[424],
                baseClose = close, weekWidth = 2.0, weekRvWidth = 10.0, maxpainExpiry = expiry, maxpainStrike = center, putWallStrike = center - 10, callWallStrike = center + 10,
                gexWeekly = 1.61e9, pcrVolume = 0.93, pcrOi = 1.55, pcrPercentile = 52.0, iv30 = 0.188, iv60 = 0.2, skew30 = 0.038,
            ),
        )
        val offsets = listOf(-10, -6, -2, 0, 2, 6, 10)
        val contracts = offsets.flatMapIndexed { n, offset ->
            listOf(OptionType.PUT to 100L * (n + 1), OptionType.CALL to 50L * (n + 1)).map { (type, oi) -> option(center + offset, type, expiry, oi) }
        } + option(center, OptionType.PUT, days[440], 99_999)
        options.insertAll(contracts)

        val detail = timed("/api/tickers/aaa")
        assertThat(keys(detail)).containsExactlyInAnyOrder("publication", "analysis", "indicators", "options")
        assertThat(keys(detail["analysis"])).isEqualTo(summaryKeys)
        val indicators = detail["indicators"]
        assertThat(indicators.map { it["id"].asText() }).containsExactlyElementsOf(TaRules.INDICATORS)
        assertThat(keys(indicators[0])).containsExactlyInAnyOrder("id", "value", "extra", "vote", "displayOnly")
        assertThat(indicators.filter { it["displayOnly"].asBoolean() }.map { it["id"].asText() }).containsExactly("atr", "rv", "iv")
        val option = detail["options"]
        assertThat(keys(option)).containsExactlyInAnyOrder(
            "put", "pain", "call", "gex", "pcr", "pcrRank", "oiPcr", "iv", "ivRank", "skew", "term", "low", "high", "sigma", "expiryType", "strikesExpiry", "strikes",
        )
        assertThat(option["expiryType"].asText()).isEqualTo("WEEKLY")
        assertThat(listOf("put", "pain", "call", "gex").map { option[it].asDouble() }).containsExactly(center - 10, center, center + 10, 1.61e9)
        assertThat(option["iv"].asDouble()).isCloseTo(18.8, within(1e-9))
        assertThat(option["skew"].asDouble()).isCloseTo(3.8, within(1e-9))
        assertThat(option["term"].asDouble()).isCloseTo(0.94, within(1e-9))
        assertThat(option["ivRank"].asDouble()).isEqualTo(34.0)
        assertThat(option["low"].asDouble()).isCloseTo(close - 2, within(1e-9))
        assertThat(option["strikesExpiry"].asText()).isEqualTo(expiry.toString())
        assertThat(keys(option["strikes"][0])).containsExactlyInAnyOrder("strike", "put", "call")
        assertThat(option["strikes"].map { it["strike"].asDouble() - center }).containsExactly(10.0, 2.0, 0.0, -2.0, -10.0)
        assertThat(option["strikes"][2]["put"].asLong()).isEqualTo(400)

        val chart = timed("/api/tickers/AAA/chart")
        assertThat(keys(chart)).containsExactlyInAnyOrder("bars", "lines", "ichimokuFuture", "stored")
        val bars = chart["bars"]
        assertThat(bars).hasSize(260)
        assertThat(keys(bars[0])).containsExactlyInAnyOrder("time", "open", "high", "low", "close", "volume")
        assertThat(bars.last()["time"].asText()).isEqualTo(base.toString())
        val lines = chart["lines"]
        assertThat(keys(lines)).containsExactlyInAnyOrder(
            "ma20", "ma50", "ma200", "macd", "adx", "plus", "minus", "donHigh", "donLow", "tenkan", "kijun", "spanA", "spanB",
            "rsi", "stochK", "stochD", "roc", "bbUpper", "bbLower", "bbWidth", "bbPercent", "atr", "rv",
            "obv", "obvMa", "vr", "cmf", "relativeVolume", "volumeMa", "vwap", "mfi", "high52", "low52", "support", "resistance",
        )
        assertThat(keys(lines["macd"])).containsExactlyInAnyOrder("line", "signal", "histogram")
        assertThat(lines["rsi"]).hasSize(260)
        assertThat(lines["macd"]["line"]).hasSize(260)

        // 마지막 봉 선 값 = 그날 저장한 지표 값과 보조값. 입력을 260봉으로 자르면 EMA와 OBV가 달라져 여기서 걸린다
        val stored = indicators.associateBy { it["id"].asText() }
        val pairs = mapOf(
            "ma20" to ("ma" to "value"), "ma200" to ("ma" to "extra"), "adx" to ("adx" to "value"),
            "donHigh" to ("donchian" to "value"), "donLow" to ("donchian" to "extra"),
            "spanA" to ("ichimoku" to "value"), "spanB" to ("ichimoku" to "extra"), "rsi" to ("rsi" to "value"),
            "stochK" to ("stochastic" to "value"), "stochD" to ("stochastic" to "extra"), "roc" to ("roc" to "value"),
            "bbPercent" to ("bollinger" to "value"), "bbWidth" to ("squeeze" to "value"), "atr" to ("atr" to "value"), "rv" to ("rv" to "value"),
            "obv" to ("obv" to "value"), "vr" to ("vr" to "value"), "cmf" to ("cmf" to "value"), "relativeVolume" to ("relativeVolume" to "value"),
            "vwap" to ("vwap" to "value"), "mfi" to ("mfi" to "value"), "high52" to ("highlow" to "value"), "low52" to ("highlow" to "extra"),
            "resistance" to ("swing" to "extra"),
        )
        for ((line, target) in pairs) {
            val expected = stored.getValue(target.first)[target.second]
            val actual = lines[line].last()
            assertThat(if (actual.isNull) null else actual.asDouble()).describedAs(line).isEqualTo(if (expected.isNull) null else expected.asDouble())
        }
        assertThat(lines["macd"]["line"].last().asDouble()).isEqualTo(stored.getValue("macd")["value"].asDouble())
        assertThat(lines["macd"]["signal"].last().asDouble()).isEqualTo(stored.getValue("macd")["extra"].asDouble())

        val future = chart["ichimokuFuture"]
        assertThat(future).hasSize(26)
        assertThat(keys(future[0])).containsExactlyInAnyOrder("time", "a", "b")
        assertThat(future[0]["time"].asText()).isEqualTo(days[421].toString())
        assertThat(future.last()["time"].asText()).isEqualTo(days[446].toString())

        // 같은 날 실채점과 백테스트가 있으면 실채점, 둘 다 없는 날은 null
        val band = chart["stored"]
        assertThat(keys(band)).containsExactlyInAnyOrder("source", "grade", "score", "pcrRank", "ivRank", "sentiment", "breadth")
        assertThat(band["source"].toList().takeLast(4).map { if (it.isNull) null else it.asText() }).containsExactly("BACKTEST", null, "LIVE", "LIVE")
        assertThat(band["grade"].toList().takeLast(2).map { it.asText() }).containsExactly("UP", result.summary.grade.name)
        assertThat(band["ivRank"].toList().takeLast(4).map { if (it.isNull) null else it.asDouble() }).containsExactly(null, null, 36.0, 34.0)
        assertThat(band["sentiment"].last().asDouble()).isEqualTo(34.86)
        assertThat(band["score"]).hasSize(260)
    }

    @Test
    fun `종목 목록은 q가 없으면 마지막 공개 발표 종목 전체이고 있으면 심볼 앞부분으로 찾는다`() {
        val old = publish(prior)
        val today = publish(base)
        taScores.insertAll(listOf(row(old, "CCC", Grade.UP, 7.0)))
        taScores.insertAll(listOf("SPY", "BBB", "AAA").map { row(today, it, Grade.UP, 7.0) })

        val all = timed("/api/tickers")
        assertThat(all.map { it["symbol"].asText() }).containsExactly("AAA", "BBB", "SPY")
        assertThat(keys(all[0])).containsExactlyInAnyOrder("symbol", "name", "group")
        assertThat(all[2]["group"].asText()).isEqualTo("INDEX_ETF")
        assertThat(data("/api/tickers?q=c").map { it["symbol"].asText() }).containsExactly("CCC")
    }

    @Test
    fun `종목 찾기는 계약 모양이고 점수 순이며 직전 판단과 가격을 함께 준다`() {
        val before = publish(prior)
        publish(prior, PublicationStatus.BACKFILL)
        val today = publish(base)
        taScores.insertAll(listOf(row(before, "AAA", Grade.NEUTRAL, 0.5, trend = -0.4), row(before, "BBB", Grade.UP, 9.0)))
        taScores.insertAll(
            listOf(row(today, "CCC", Grade.UP, 7.0, split = true), row(today, "BBB", Grade.UP, 7.0), row(today, "AAA", Grade.STRONG_UP, 20.0), row(today, "DDD", Grade.DOWN, -8.0)),
        )
        // AAA는 분할 뒤처럼 원종가 880, 수정 종가 440. DDD는 지표 행 없음
        metrics.saveAll(listOf(metric(today, "AAA", 880.0), metric(today, "CCC", 30.0)))
        // AAA는 25일치에 같은 날 중복 행과 기준일 뒤 봉, BBB는 기준일 봉 없음, CCC는 봉 하나, DDD는 봉 없음
        stockBars.insertAll((396..420).map { bar("AAA", days[it], it.toDouble(), 1) })
        stockBars.insertAll(listOf(bar("AAA", base, 440.0, 1), bar("AAA", days[421], 999.0, 1)))
        stockBars.insertAll(listOf(bar("BBB", days[418], 50.0, 1), bar("BBB", prior, 51.0, 1), bar("CCC", base, 30.0, 1)))

        val screener = data("/api/tickers/screener")

        assertThat(keys(screener)).containsExactlyInAnyOrder("publication", "changesSince", "items")
        assertThat(screener["publication"]["baseSession"].asText()).isEqualTo(base.toString())
        assertThat(screener["changesSince"].asText()).isEqualTo(prior.toString())
        val items = screener["items"]
        assertThat(items.map { it["symbol"].asText() }).containsExactly("AAA", "BBB", "CCC", "DDD")
        val (aaa, bbb, ccc, ddd) = items.toList()
        assertThat(keys(aaa)).containsExactlyInAnyOrder(
            "symbol", "name", "group", "grade", "score", "split", "close", "changePercent", "recentCloses", "categories", "prior",
        )
        assertThat(aaa["name"].asText()).isEqualTo("AAA Inc.")
        assertThat(aaa["grade"].asText()).isEqualTo("STRONG_UP")
        assertThat(aaa["categories"].map { it["id"].asText() }).containsExactlyElementsOf(TaRules.CATEGORIES)
        assertThat(aaa["categories"][0]["value"].asDouble()).isEqualTo(0.6)
        assertThat(aaa["categories"][5]["value"].isNull).isTrue()

        assertThat(keys(aaa["prior"])).containsExactlyInAnyOrder("grade", "score", "categories")
        assertThat(aaa["prior"]["grade"].asText()).isEqualTo("NEUTRAL")
        assertThat(aaa["prior"]["score"].asDouble()).isEqualTo(0.5)
        assertThat(aaa["prior"]["categories"][0]["value"].asDouble()).isEqualTo(-0.4)
        assertThat(aaa["split"].asBoolean()).isFalse()
        assertThat(ccc["split"].asBoolean()).isTrue()
        assertThat(ccc["prior"].isNull).isTrue()

        assertThat(aaa["recentCloses"].map { it.asDouble() }).containsExactlyElementsOf((401..419).map { it.toDouble() } + 440.0)
        assertThat(aaa["close"].asDouble()).isEqualTo(880.0)
        assertThat(data("/api/tickers/AAA")["analysis"]["close"].asDouble()).isEqualTo(880.0)
        assertThat(aaa["changePercent"].asDouble()).isCloseTo((440.0 - 419.0) / 419.0 * 100, within(1e-9))
        assertThat(bbb["close"].isNull).isTrue()
        assertThat(bbb["changePercent"].isNull).isTrue()
        assertThat(bbb["recentCloses"].map { it.asDouble() }).containsExactly(50.0, 51.0)
        assertThat(ccc["close"].asDouble()).isEqualTo(30.0)
        assertThat(ccc["changePercent"].isNull).isTrue()
        assertThat(ddd["close"].isNull).isTrue()
        assertThat(ddd["recentCloses"]).isEmpty()
    }

    @Test
    fun `종목 찾기의 등락률은 직전 거래일 봉이 있을 때만 주고 휴장일은 건너뛴다`() {
        taScores.insertAll(listOf(row(publish(base), "AAA", Grade.UP, 7.0)))
        stockBars.insertAll(listOf(bar("AAA", days[418], 100.0, 1), bar("AAA", base, 110.0, 1)))

        val missing = data("/api/tickers/screener")["items"][0]
        assertThat(missing["changePercent"].isNull).isTrue()
        assertThat(missing["recentCloses"].map { it.asDouble() }).containsExactly(100.0, 110.0)

        sessions.deleteById(prior)
        assertThat(data("/api/tickers/screener")["items"][0]["changePercent"].asDouble()).isCloseTo(10.0, within(1e-9))
    }

    @Test
    fun `종목 찾기는 0 이하나 유한하지 않은 수정 종가를 없는 봉으로 본다`() {
        // 심볼마다 (직전 거래일 종가, 기준일 종가)
        val closes = mapOf(
            "AAA" to (100.0 to 0.0), "BBB" to (100.0 to Double.NaN),
            "CCC" to (0.0 to 100.0), "DDD" to (-5.0 to 100.0), "SPY" to (Double.POSITIVE_INFINITY to 100.0),
        )
        val today = publish(base)
        taScores.insertAll(closes.keys.map { row(today, it, Grade.UP, 7.0) })
        stockBars.insertAll(
            closes.flatMap { (symbol, pair) -> listOf(bar(symbol, days[418], 90.0, 1), bar(symbol, prior, pair.first, 1), bar(symbol, base, pair.second, 1)) },
        )

        val items = data("/api/tickers/screener")["items"].associateBy { it["symbol"].asText() }

        assertThat(items.keys).isEqualTo(closes.keys)
        items.values.forEach { assertThat(it["changePercent"].isNull).isTrue() }
        val recent = items.mapValues { (_, item) -> item["recentCloses"].map { it.asDouble() } }
        assertThat(recent).isEqualTo(
            mapOf(
                "AAA" to listOf(90.0, 100.0), "BBB" to listOf(90.0, 100.0),
                "CCC" to listOf(90.0, 100.0), "DDD" to listOf(90.0, 100.0), "SPY" to listOf(90.0, 100.0),
            ),
        )
    }

    @Test
    fun `같은 날 공개 발표가 둘이면 종목 찾기는 현재와 직전 모두 나중 발표를 쓴다`() {
        val ids = listOf(prior, prior, base, base).map { publish(it) }
        taScores.insertAll(ids.mapIndexed { i, id -> row(id, "AAA", Grade.UP, i + 1.0) })

        val item = data("/api/tickers/screener")["items"].single()

        assertThat(item["score"].asDouble()).isEqualTo(4.0)
        assertThat(item["prior"]["score"].asDouble()).isEqualTo(2.0)
    }

    @Test
    fun `직전 공개 발표가 없으면 종목 찾기의 변화 기준일과 직전 판단이 null이다`() {
        taScores.insertAll(listOf(row(publish(base), "AAA", Grade.UP, 7.0)))
        val screener = data("/api/tickers/screener")
        assertThat(screener["changesSince"].isNull).isTrue()
        assertThat(screener["items"][0]["prior"].isNull).isTrue()
    }

    @Test
    fun `이름이 비어 저장된 기타 ETF도 응답에는 한글 이름이 나간다`() {
        val symbols = listOf("GLD", "SOXX", "DRAM")
        instruments.saveAll(symbols.map { Instrument(symbol = it, name = null, symbolGroup = SymbolGroup.OTHER_ETF, inSp500 = false, asOfDate = null) })
        val before = publish(prior)
        val today = publish(base)
        taScores.insertAll(listOf(row(before, "SOXX", Grade.NEUTRAL, 1.0)))
        taScores.insertAll(symbols.map { row(today, it, Grade.UP, 7.0) })
        val names = mapOf("GLD" to "금 ETF", "SOXX" to "아이셰어즈 반도체 ETF", "DRAM" to "라운드힐 메모리 반도체 ETF")

        fun named(list: JsonNode) = list.associate { it["symbol"].asText() to it["name"].asText() }
        assertThat(named(data("/api/tickers/screener")["items"])).isEqualTo(names)
        assertThat(named(data("/api/tickers"))).isEqualTo(names)
        assertThat(named(data("/api/tickers?q=soxx"))).containsValue(names["SOXX"])
        assertThat(data("/api/tickers/SOXX")["analysis"]["name"].asText()).isEqualTo(names["SOXX"])
        assertThat(named(data("/api/dashboard")["changes"])).isEqualTo(mapOf("SOXX" to names["SOXX"]))
    }

    // 이번 주 만기 없이 월물 값만 있는 지표 행
    private fun monthlyOnly(publicationId: Long, expiry: LocalDate) = TickerDailyMetric(
        publicationId = publicationId, symbol = "AAA", baseSession = base, targetSession = days[421], weekTargetSession = days[424], baseClose = 100.0,
        weekRvWidth = 3.0, monthlyExpiry = expiry, monthlyMaxpainStrike = 110.0, monthlyPutWallStrike = 80.0, monthlyCallWallStrike = 120.0,
        gexMonthly = 2.0e8,
    )

    // 행사가 10개의 풋과 콜 20계약과 130 콜. withOi가 null이면 미결제약정이 모두 비고, 아니면 앞에서 withOi개만 10이고 나머지는 0
    private fun monthlyContracts(expiry: LocalDate, withOi: Int?, session: LocalDate = base): List<OptionDaily> =
        listOf(80, 96, 97, 98, 99, 100, 101, 102, 110, 120)
            .flatMap { strike -> listOf(OptionType.PUT, OptionType.CALL).map { strike.toDouble() to it } }
            .plus(130.0 to OptionType.CALL)
            .mapIndexed { i, (strike, type) -> option(strike, type, expiry, withOi?.let { if (i < it) 10L else 0L }, session) }

    private fun option(strike: Double, type: OptionType, expiry: LocalDate, oi: Long?, session: LocalDate = base): OptionDaily {
        val code = "AAA" + expiry.format(java.time.format.DateTimeFormatter.ofPattern("yyMMdd")) +
            (if (type == OptionType.CALL) "C" else "P") + "%08d".format((strike * 1000).toLong())
        return OptionDaily(
            contractSymbol = code, underlying = "AAA", expirationDate = expiry, strike = strike, optionType = type,
            sessionDate = session, provider = Feeds.PROVIDER_ALPACA, feed = Feeds.INDICATIVE, receivedAt = Instant.EPOCH,
            openInterest = oi, oiAsOfDate = if (oi == null) null else session,
        )
    }
}
