package com.option.domain.trading

import java.math.BigDecimal
import com.option.domain.trading.repository.FillJdbcRepository
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.option.domain.market.entity.MarketSession
import com.option.domain.market.entity.StockDaily
import com.option.domain.market.repository.MarketSessionRepository
import com.option.domain.market.repository.StockDailyRepository
import com.option.domain.market.service.UniverseService
import com.option.domain.model.calculator.ta.Grade
import com.option.domain.model.entity.Publication
import com.option.domain.model.entity.TaScore
import com.option.domain.model.repository.PublicationRepository
import com.option.domain.model.repository.TaScoreBatchRepository
import com.option.domain.model.vo.PublicationStatus
import com.option.domain.trading.dto.PlaceOrderRequest
import com.option.domain.trading.repository.TradingJdbcRepository
import com.option.domain.trading.service.TradingService
import com.option.domain.trading.service.TradingSymbolCache
import com.option.domain.trading.vo.OrderSide
import com.option.global.apiPayLoad.exception.BusinessException
import com.option.global.properties.TradingProperties
import com.option.global.security.jwt.JwtTokenProvider
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.jdbc.CannotGetJdbcConnectionException
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID

class TradingSignalReportIntegrationTest : TradingTestSupport() {
    @Autowired lateinit var mockMvc: MockMvc
    @Autowired lateinit var objectMapper: ObjectMapper
    @Autowired lateinit var jwt: JwtTokenProvider
    @Autowired lateinit var sessions: MarketSessionRepository
    @Autowired lateinit var publications: PublicationRepository
    @Autowired lateinit var taScores: TaScoreBatchRepository
    @Autowired lateinit var stockDaily: StockDailyRepository

    private fun send(userId: Long?, request: MockHttpServletRequestBuilder): MockHttpServletResponse {
        if (userId != null) request.header(HttpHeaders.AUTHORIZATION, "Bearer ${jwt.createAccessToken(userId)}")
        val first = mockMvc.perform(request).andReturn()
        return if (first.request.isAsyncStarted) mockMvc.perform(asyncDispatch(first)).andReturn().response else first.response
    }

    private fun MockHttpServletResponse.tree(): JsonNode = objectMapper.readTree(getContentAsString(Charsets.UTF_8))

    private fun publish(publishedAt: Instant, day: Int, grades: Map<String, Grade>): Long {
        val publication = publications.save(
            Publication(
                sessionDate = LocalDate.of(2026, 12, day), modelVersion = "composite-v1",
                status = PublicationStatus.PUBLISHED, publishedAt = publishedAt,
            ),
        )
        taScores.insertAll(
            grades.map { (symbol, grade) ->
                TaScore(
                    publicationId = publication.publicationId!!, symbol = symbol, score = 0.0, rawScore = 0.0, factor = 1.0,
                    grade = grade, validCount = 0, upCount = 0, neutralCount = 0, downCount = 0, split = false,
                    rulesVersion = "r1", calibVersion = "c1", trend = null, momentum = null, volatility = null, volume = null,
                    levels = null, positioning = null, options = null, market = null, events = emptyList(),
                    wallPublicationId = null, wallPut = null, wallCall = null, votes = emptyMap(), values = emptyMap(),
                    extras = emptyMap(),
                )
            },
        )
        return publication.publicationId!!
    }

    private fun dailyClose(symbol: String, price: Double) {
        stockDaily.save(
            StockDaily(
                symbol = symbol, sessionDate = LocalDate.of(2026, 12, 18), feed = "sip", openPrice = price, highPrice = price,
                lowPrice = price, closeRaw = price, closeAdj = price, volume = 1, tradeCount = null, vwap = null, receivedAt = T0,
            ),
        )
    }

    private fun forwardReturn(day: Int, r5: Double) {
        jdbc.update(
            "INSERT INTO forward_return (symbol, base_session, r5, created_at, updated_at) VALUES ('AAA', ?::date, ?, now(), now())",
            "2026-12-$day",
            r5,
        )
    }

    private fun fillAt(at: Instant, prices: Map<String, String>) {
        prices.forEach { (symbol, price) -> bar(symbol, at.plusSeconds(60), price) }
        engine.fill(at.plusSeconds(600))
    }

    @Test
    fun `시그널별 실현과 평가손익을 합치고 적용 발표의 5일 수익률을 평균 낸다`() {
        assertThat(send(null, get("/api/trading/signal-report")).status).isEqualTo(401)
        send(1, get("/api/trading/signal-report")).let {
            assertThat(it.status).isEqualTo(404)
            assertThat(it.tree()["error"]["code"].asText()).isEqualTo("T002")
        }
        account(1)
        val empty = send(1, get("/api/trading/signal-report")).tree()["data"]
        assertThat(empty["summary"]["returnRate"].isNull).isTrue()

        publish(T0.minusSeconds(100), 17, mapOf("AAA" to Grade.UP, "BBB" to Grade.STRONG_DOWN))
        accept(buy(1, 10_000, "AAA"), buy(1, 10_000, "BBB"), buy(1, 10_000, "CCC"))
        fillAt(T0, mapOf("AAA" to "10", "BBB" to "10", "CCC" to "10"))
        val t1 = T0.plusSeconds(1800)
        accept(sell(1, "2", "AAA", t1), sell(1, "1", "BBB", t1))
        fillAt(t1, mapOf("AAA" to "12", "BBB" to "10"))
        publish(T0.plusSeconds(3000), 18, mapOf("AAA" to Grade.UP))
        val t2 = T0.plusSeconds(3600)
        accept(sell(1, "2", "AAA", t2))
        fillAt(t2, mapOf("AAA" to "12"))
        forwardReturn(17, 0.02)
        forwardReturn(18, 0.04)
        // BBB는 일봉 종가로, CCC는 가격이 없어 평가손익 0으로 본다
        jdbc.update("DELETE FROM minute_bar WHERE symbol IN ('BBB', 'CCC')")
        dailyClose("BBB", 9.0)

        val data = send(1, get("/api/trading/signal-report")).tree()["data"]

        fun row(node: JsonNode) = listOf(
            "buyOrderCount", "totalCostCents", "realizedPnlCents", "unrealizedPnlCents", "totalPnlCents", "sellOrderCount",
        ).map { node[it].asLong() }
        val (follow, contrarian, neutral) = data["groups"].toList()
        assertThat(data["groups"].map { it["signal"].asText() }).containsExactly("FOLLOW", "CONTRARIAN", "NEUTRAL")
        assertThat(row(follow)).containsExactly(1, 10_000, 800, 1_200, 2_000, 1)
        assertThat(row(contrarian)).containsExactly(1, 10_000, 0, -900, -900, 2)
        assertThat(row(neutral)).containsExactly(1, 10_000, 0, 0, 0, 0)
        assertThat(row(data["summary"])).containsExactly(3, 30_000, 800, 300, 1_100, 3)
        assertThat(follow["returnRate"].asDouble()).isEqualTo(0.2)
        assertThat(follow["evaluatedSellCount"].asInt()).isZero()
        assertThat(follow["avgForwardReturn5d"].isNull).isTrue()
        assertThat(contrarian["evaluatedSellCount"].asInt()).isEqualTo(2)
        assertThat(contrarian["avgForwardReturn5d"].asDouble()).isEqualTo(0.03)
        assertReconciled()
    }

    private fun session(open: Instant, close: Instant) {
        sessions.save(MarketSession(LocalDate.ofInstant(open, ZoneOffset.UTC), open, close))
    }

    private fun quote(symbol: String) = send(1, get("/api/trading/quotes/$symbol")).tree()["data"]

    @Test
    fun `시세는 지연 가격과 등급과 정지 여부와 체결 예정 시각을 준다`() {
        assertThat(send(null, get("/api/trading/quotes/AAA")).status).isEqualTo(401)
        listOf("A_B", "A".repeat(17)).forEach { assertThat(send(1, get("/api/trading/quotes/$it")).status).`as`(it).isEqualTo(400) }

        val none = quote("BRK.B")
        assertThat(none["priceSource"].asText()).isEqualTo("NONE")
        listOf("delayedPrice", "barAt", "grade", "publicationId", "estimatedFillBarAt", "estimatedConfirmAt")
            .forEach { assertThat(none[it].isNull).`as`(it).isTrue() }
        assertThat(none["halted"].asBoolean()).isFalse()

        val now = Instant.now().truncatedTo(ChronoUnit.SECONDS)
        dailyClose("AAA", 9.5)
        val publication = publish(now.minusSeconds(60), 17, mapOf("AAA" to Grade.UP))
        session(now.plusSeconds(3600), now.plusSeconds(7200))
        val daily = quote("aaa")
        assertThat(daily["symbol"].asText()).isEqualTo("AAA")
        assertThat(daily["priceSource"].asText()).isEqualTo("DAILY_CLOSE")
        assertThat(daily["delayedPrice"].asDouble()).isEqualTo(9.5)
        assertThat(daily["grade"].asText()).isEqualTo("UP")
        assertThat(daily["publicationId"].asLong()).isEqualTo(publication)
        assertThat(Instant.parse(daily["estimatedFillBarAt"].asText())).isEqualTo(now.plusSeconds(3600))
        assertThat(Instant.parse(daily["estimatedConfirmAt"].asText())).isEqualTo(now.plusSeconds(3600 + 17 * 60))

        sessions.deleteAll()
        session(now.minusSeconds(3600), now.plusSeconds(3600))
        bar("AAA", T0, "11")
        jdbc.update("INSERT INTO trading_symbol_halt (symbol, reason, detected_at, detected_date) VALUES ('AAA', 'TEST', now(), current_date)")
        val minute = quote("AAA")
        assertThat(minute["priceSource"].asText()).isEqualTo("MINUTE_BAR")
        assertThat(minute["delayedPrice"].asDouble()).isEqualTo(11.0)
        assertThat(Instant.parse(minute["barAt"].asText())).isEqualTo(T0)
        assertThat(minute["halted"].asBoolean()).isTrue()
        assertThat(Instant.parse(minute["estimatedFillBarAt"].asText())).isBetween(now.minusSeconds(960), now.minusSeconds(780))
    }

    @Test
    fun `유니버스에 없는 종목은 새 주문만 막고 기존 주문 재시도는 돌려준다`() {
        // 테스트 유니버스는 AAA, BBB다
        account(1)
        fun order(symbol: String, cents: Int = 100, id: UUID = UUID.randomUUID()) = post("/api/trading/orders")
            .contentType(MediaType.APPLICATION_JSON)
            .content("""{"clientOrderId":"$id","symbol":"$symbol","side":"BUY","amountCents":$cents}""")

        val unknown = send(1, order("ZZZ"))
        assertThat(unknown.status).isEqualTo(400)
        assertThat(unknown.tree()["error"]["code"].asText()).isEqualTo("T008")
        assertThat(count("trade_order")).isZero()
        assertThat(send(1, order("aaa")).status).isEqualTo(201)

        val id = UUID.randomUUID()
        accept(buy(1, 100, "ZZZ", id = id))
        assertThat(send(1, order("zzz", id = id)).status).isEqualTo(200)
        val conflict = send(1, order("ZZZ", 200, id))
        assertThat(conflict.status).isEqualTo(409)
        assertThat(conflict.tree()["error"]["code"].asText()).isEqualTo("T004")
        assertReconciled()

        // 유니버스가 비어 있으면 매수를 받지 않는다
        assertThat(emptyCache().isAllowed("ZZZ")).isFalse()
    }

    private fun emptyCache() =
        TradingSymbolCache(mock<UniverseService> { on { symbols() } doReturn emptyList() }).also { it.refresh() }

    @Test
    fun `유니버스 밖 종목도 매도는 접수하고 보유하지 않으면 거절로 저장한다`() {
        account(1)
        accept(buy(1, 1_000, "ZZZ"))
        fillAt(T0, mapOf("ZZZ" to "10"))
        fun sellOrder(symbol: String) = send(
            1,
            post("/api/trading/orders").contentType(MediaType.APPLICATION_JSON)
                .content("""{"clientOrderId":"${UUID.randomUUID()}","symbol":"$symbol","side":"SELL","quantity":1}"""),
        )

        val held = sellOrder("ZZZ")
        val missing = sellOrder("YYY")

        assertThat(held.status).isEqualTo(201)
        assertThat(held.tree()["data"]["status"].asText()).isEqualTo("OPEN")
        assertThat(missing.status).isEqualTo(201)
        assertThat(missing.tree()["data"]["status"].asText()).isEqualTo("REJECTED")
        assertThat(missing.tree()["data"]["rejectReason"].asText()).isEqualTo("INSUFFICIENT_POSITION")
        assertReconciled()
    }

    @Test
    fun `목록 밖 매수의 주문 조회가 커넥션을 못 얻으면 T009다`() {
        val failing = mock<TradingJdbcRepository> {
            on { findOrder(any(), any()) } doAnswer { throw CannotGetJdbcConnectionException("down") }
        }
        val service = TradingService(
            failing, mock(), sessions, Clock.systemUTC(), emptyCache(), mock(), mock(), TradingProperties(), mock(), transactionManager,
        )

        assertThatThrownBy { service.placeOrder(1, PlaceOrderRequest(UUID.randomUUID(), "ZZZ", OrderSide.BUY, 100, null)) }
            .isInstanceOfSatisfying(BusinessException::class.java) { assertThat(it.errorCode.code).isEqualTo("T009") }
    }

    @Test
    fun `새 주문의 접수 전 시세 조회가 커넥션을 못 얻으면 T009다`() {
        val failing = mock<FillJdbcRepository> {
            on { isHalted(any()) } doAnswer { throw CannotGetJdbcConnectionException("down") }
        }
        val cache = TradingSymbolCache(mock<UniverseService> { on { symbols() } doReturn listOf("AAA") }).also { it.refresh() }
        val service = TradingService(
            mock(), mock(), sessions, Clock.systemUTC(), cache, mock(), failing, TradingProperties(), mock(), transactionManager,
        )

        assertThatThrownBy { service.placeOrder(1, PlaceOrderRequest(UUID.randomUUID(), "AAA", OrderSide.BUY, null, BigDecimal.ONE)) }
            .isInstanceOfSatisfying(BusinessException::class.java) { assertThat(it.errorCode.code).isEqualTo("T009") }
    }

    @Test
    fun `일봉보다 이른 날의 분봉은 시세와 평가에 쓰지 않는다`() {
        account(1)
        accept(buy(1, 1_000, "AAA"))
        fillAt(T0, mapOf("AAA" to "10"))
        jdbc.update("DELETE FROM minute_bar")
        bar("AAA", Instant.parse("2026-12-17T15:00:00Z"), "20")
        dailyClose("AAA", 12.0)
        fun unrealized() = send(1, get("/api/trading/signal-report")).tree()["data"]["summary"]["unrealizedPnlCents"].asLong()

        assertThat(quote("AAA")["priceSource"].asText()).isEqualTo("DAILY_CLOSE")
        assertThat(quote("AAA")["delayedPrice"].asDouble()).isEqualTo(12.0)
        assertThat(unrealized()).isEqualTo(200)

        bar("AAA", Instant.parse("2026-12-18T15:00:00Z"), "13")
        assertThat(quote("AAA")["priceSource"].asText()).isEqualTo("MINUTE_BAR")
        assertThat(unrealized()).isEqualTo(300)
        assertReconciled()
    }
}
