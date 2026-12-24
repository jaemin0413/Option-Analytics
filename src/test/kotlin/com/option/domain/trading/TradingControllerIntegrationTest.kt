package com.option.domain.trading

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.option.domain.market.entity.MarketSession
import com.option.domain.market.repository.MarketSessionRepository
import com.option.domain.market.repository.MinuteBarJdbcRepository
import com.option.domain.market.repository.MinuteBarRow
import com.option.domain.trading.dto.CreateAccountRequest
import com.option.domain.trading.dto.OrderCommand
import com.option.domain.trading.intake.OrderIntake
import com.option.domain.trading.repository.FillJdbcRepository
import com.option.domain.trading.repository.TradingReportJdbcRepository
import com.option.domain.trading.service.TradingService
import com.option.domain.trading.service.TradingSymbolCache
import com.option.global.properties.TradingProperties
import com.option.domain.user.dto.request.SignUpRequest
import com.option.domain.user.repository.UserRepository
import com.option.domain.user.service.AuthService
import com.option.global.apiPayLoad.exception.BusinessException
import com.option.global.security.jwt.JwtTokenProvider
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

class TradingControllerIntegrationTest : TradingTestSupport() {
    @Autowired lateinit var mockMvc: MockMvc
    @Autowired lateinit var objectMapper: ObjectMapper
    @Autowired lateinit var jwt: JwtTokenProvider
    @Autowired lateinit var sessions: MarketSessionRepository
    @Autowired lateinit var tradingService: TradingService
    @Autowired lateinit var orderIntake: OrderIntake
    @Autowired lateinit var authService: AuthService
    @Autowired lateinit var users: UserRepository
    @Autowired lateinit var dataSource: DataSource
    @Autowired lateinit var symbolCache: TradingSymbolCache
    @Autowired lateinit var reports: TradingReportJdbcRepository
    @Autowired lateinit var fills: FillJdbcRepository
    @Autowired lateinit var minuteBars: MinuteBarJdbcRepository

    private val later = T0.plusSeconds(3600)

    private fun positions(accountId: Long) = repository.findAccountWithPositions(accountId)!!.positions

    private fun send(userId: Long?, request: MockHttpServletRequestBuilder): MockHttpServletResponse {
        if (userId != null) request.header(HttpHeaders.AUTHORIZATION, "Bearer ${jwt.createAccessToken(userId)}")
        val first = mockMvc.perform(request).andReturn()
        return if (first.request.isAsyncStarted) mockMvc.perform(asyncDispatch(first)).andReturn().response else first.response
    }

    private fun json(url: String, body: String) = post(url).contentType(MediaType.APPLICATION_JSON).content(body)

    private fun MockHttpServletResponse.tree(): JsonNode = objectMapper.readTree(getContentAsString(Charsets.UTF_8))

    private fun signUp(): Long {
        val email = "trading-${UUID.randomUUID()}@example.com"
        authService.signUp(SignUpRequest(email, "test-password"))
        return users.findByEmail(email)!!.id!!
    }

    @Test
    fun `HTTP 계좌 개설부터 접수 중복 충돌 조회 취소까지`() {
        // 장외로 고정해 분이 넘어가도 취소 마감에 걸리지 않게 한다
        val now = Instant.now()
        sessions.save(
            MarketSession(LocalDate.ofInstant(now, ZoneOffset.UTC), now.plusSeconds(3600), now.plusSeconds(7200)),
        )
        val id = UUID.randomUUID()
        fun order(extra: String = """"side":"BUY","amountCents":1000""", clientOrderId: UUID = id) =
            json("/api/trading/orders", """{"clientOrderId":"$clientOrderId","symbol":"aaa",$extra}""")

        listOf("/api/trading/account", "/api/trading/orders", "/api/trading/orders/$id").forEach {
            assertThat(send(null, get(it)).status).`as`(it).isEqualTo(401)
        }
        assertThat(send(null, delete("/api/trading/orders/$id")).status).isEqualTo(401)
        assertThat(send(null, order()).status).isEqualTo(401)
        val user = signUp()
        val other = signUp()
        assertThat(send(user, order()).also { assertThat(it.tree()["error"]["code"].asText()).isEqualTo("T002") }.status).isEqualTo(404)

        val open = json("/api/trading/account", """{"initialCashCents":5000}""")
        assertThat(send(user, open).status).isEqualTo(201)
        assertThat(send(user, json("/api/trading/account", """{"initialCashCents":5000}""")).status).isEqualTo(409)
        assertThat(send(user, json("/api/trading/account", """{"initialCashCents":1}""")).status).isEqualTo(400)

        val created = send(user, order())
        assertThat(created.status).isEqualTo(201)
        assertThat(created.tree()["data"]["status"].asText()).isEqualTo("OPEN")
        assertThat(created.tree()["data"]["symbol"].asText()).isEqualTo("AAA")
        val duplicate = send(user, order())
        assertThat(duplicate.status).isEqualTo(200)
        assertThat(duplicate.tree()["data"]).isEqualTo(created.tree()["data"])
        val conflict = send(user, order(""""side":"BUY","amountCents":2000"""))
        assertThat(conflict.status).isEqualTo(409)
        assertThat(conflict.tree()["error"]["code"].asText()).isEqualTo("T004")

        listOf(""""side":"BUY","amountCents":1000,"quantity":1""", """"side":"SELL","amountCents":1000,"quantity":1""", """"side":"BUY"""", """"side":"SELL"""")
            .forEach { body ->
                val invalid = send(user, order(body, UUID.randomUUID()))
                assertThat(invalid.status).`as`(body).isEqualTo(400)
                assertThat(invalid.tree()["error"]["code"].asText()).`as`(body).isEqualTo("T005")
            }
        assertThat(send(user, order(""""side":"SELL","quantity":1.0000001""", UUID.randomUUID())).status).isEqualTo(400)

        val account = send(user, get("/api/trading/account")).tree()["data"]
        assertThat(account["cashAvailableCents"].asLong()).isEqualTo(4000)
        assertThat(account["cashReservedCents"].asLong()).isEqualTo(1000)
        assertThat(send(user, get("/api/trading/orders")).tree()["data"]).hasSize(1)
        assertThat(send(user, get("/api/trading/orders/$id")).status).isEqualTo(200)
        // 남의 주문은 보이지 않는다
        assertThat(send(other, get("/api/trading/orders/$id")).status).isEqualTo(404)

        val cancelled = send(user, delete("/api/trading/orders/$id"))
        assertThat(cancelled.status).isEqualTo(200)
        assertThat(cancelled.tree()["data"]["status"].asText()).isEqualTo("CANCELLED")
        assertThat(send(user, delete("/api/trading/orders/$id")).tree()["error"]["code"].asText()).isEqualTo("T006")
        assertReconciled()
    }

    @Test
    fun `마감이 지난 주문의 취소는 409다`() {
        account(7)
        val order = buy(7, 100, at = Instant.now().minusSeconds(1800))
        accept(order)

        val response = send(7, delete("/api/trading/orders/${order.clientOrderId}"))

        assertThat(response.status).isEqualTo(409)
        assertThat(response.tree()["error"]["code"].asText()).isEqualTo("T007")
    }

    @Test
    fun `계좌 잠금이 접수 제한 시간을 넘기면 503이고 저장하지 않는다`() {
        account(7)
        // FOR UPDATE는 주문 INSERT에서, FOR NO KEY UPDATE는 잔고 UPDATE에서 막힌다
        listOf("FOR UPDATE", "FOR NO KEY UPDATE").forEach { lock ->
            dataSource.connection.use {
                it.autoCommit = false
                it.createStatement().execute("SELECT 1 FROM trading_account WHERE account_id = 7 $lock")
                try {
                    val response = send(
                        7,
                        json("/api/trading/orders", """{"clientOrderId":"${UUID.randomUUID()}","symbol":"AAA","side":"BUY","amountCents":100}"""),
                    )

                    assertThat(response.status).`as`(lock).isEqualTo(503)
                    assertThat(response.tree()["error"]["code"].asText()).`as`(lock).isEqualTo("T009")
                } finally {
                    it.rollback()
                }
            }
        }
        assertThat(count("trade_order")).isZero()
        assertReconciled()
    }

    @Test
    fun `소수나 문자열 금액과 숫자 side와 범위 밖 수량은 400이고 아무것도 바꾸지 않는다`() {
        account(7)
        listOf(
            """"side":"BUY","amountCents":100.99""",
            """"side":"BUY","amountCents":"100"""",
            """"side":0,"amountCents":100""",
            """"side":"1","quantity":1""",
            """"side":"SELL","quantity":1e2147483647""",
        ).forEach { body ->
            val request = json("/api/trading/orders", """{"clientOrderId":"${UUID.randomUUID()}","symbol":"AAA",$body}""")
            assertThat(send(7, request).status).`as`(body).isEqualTo(400)
        }
        listOf("1000000000.9", "null").forEach { cash ->
            val request = json("/api/trading/account", """{"initialCashCents":$cash}""")
            assertThat(send(8, request).status).`as`(cash).isEqualTo(400)
        }

        assertThat(count("trading_account")).isEqualTo(1)
        assertThat(count("trade_order")).isZero()
        assertThat(count("cash_ledger")).isEqualTo(1)
        assertThat(repository.findAccountWithPositions(7)!!.cashAvailableCents).isEqualTo(100_000)
    }

    @Test
    fun `탈퇴한 사용자의 남은 토큰으로는 계좌를 만들 수 없다`() {
        val userId = signUp()
        assertThat(send(userId, delete("/api/auth/withdraw")).status).isEqualTo(200)

        val response = send(userId, json("/api/trading/account", """{"initialCashCents":5000}"""))

        assertThat(response.status).isEqualTo(401)
        assertThat(response.tree()["error"]["code"].asText()).isEqualTo("A006")
        assertNoTradingData(userId)
    }

    private fun assertNoTradingData(userId: Long) = listOf("trading_account", "cash_ledger").forEach {
        assertThat(count("$it WHERE account_id = $userId")).`as`(it).isZero()
    }

    // first를 커밋하지 않은 채 second가 잠금에서 기다리는 것을 확인하고 커밋한다
    private fun overlap(first: () -> Unit, second: () -> Unit): Future<*> {
        val pool = Executors.newSingleThreadExecutor()
        try {
            val waiting = inTx {
                first()
                val future = pool.submit(Callable { second() })
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                while (count("pg_locks WHERE NOT granted") == 0L) {
                    check(!future.isDone && System.nanoTime() < deadline) { "두 번째 작업이 잠금에서 기다리지 않았습니다" }
                    Thread.sleep(10)
                }
                future
            }
            pool.shutdown()
            check(pool.awaitTermination(10, TimeUnit.SECONDS))
            return waiting
        } finally {
            pool.shutdownNow()
        }
    }

    private fun createAccount(userId: Long) {
        tradingService.createAccount(userId, CreateAccountRequest(5_000))
    }

    @Test
    fun `탈퇴 중에 들어온 계좌 개설은 기다렸다가 실패한다`() {
        val userId = signUp()

        val create = overlap({ authService.withdraw(userId) }, { createAccount(userId) })

        assertThatThrownBy { create.get() }.isInstanceOf(ExecutionException::class.java)
            .cause().isInstanceOfSatisfying(BusinessException::class.java) { assertThat(it.errorCode.code).isEqualTo("A006") }
        assertNoTradingData(userId)
    }

    @Test
    fun `계좌 개설 중에 들어온 탈퇴는 기다렸다가 그 계좌까지 지운다`() {
        val userId = signUp()

        overlap({ createAccount(userId) }, { authService.withdraw(userId) }).get()

        assertThat(users.existsById(userId)).isFalse()
        assertNoTradingData(userId)
    }

    @Test
    fun `탈퇴하면 그 계좌의 거래 데이터만 모두 지운다`() {
        val userId = signUp()
        val other = userId + 1000
        account(userId, other)
        accept(buy(userId, 1_000), buy(other, 1_000))
        bar("AAA", T0.plusSeconds(60), "10")
        engine.fill(later)

        assertThat(send(userId, delete("/api/auth/withdraw")).status).isEqualTo(200)

        listOf("trading_account", "trade_order", "trade_position", "trade_lot", "cash_ledger").forEach {
            assertThat(count("$it WHERE account_id = $userId")).`as`(it).isZero()
            assertThat(count("$it WHERE account_id = $other")).`as`(it).isPositive()
        }
        assertReconciled()
    }

    private fun session(open: Instant, close: Instant) {
        sessions.save(MarketSession(LocalDate.ofInstant(open, ZoneOffset.UTC), open, close))
    }

    private fun assertCancel(command: OrderCommand, errorCode: String?) {
        accept(command)
        val cancel = { tradingService.cancelOrder(command.accountId, command.clientOrderId) }
        if (errorCode == null) {
            assertThat(cancel().status.name).isEqualTo("CANCELLED")
        } else {
            assertThatThrownBy { cancel() }
                .isInstanceOfSatisfying(BusinessException::class.java) { assertThat(it.errorCode.code).isEqualTo(errorCode) }
        }
    }

    @Test
    fun `취소는 장중에는 체결 가능 시각 전까지 장외에는 다음 개장 전까지다`() {
        account(1)
        val now = Instant.now()
        fun past() = buy(1, 100, at = now.minusSeconds(1800))
        fun pending() = buy(1, 100, at = now.plusSeconds(30))

        // 거래일 자료가 없으면 체결 가능 시각까지
        assertCancel(pending(), null)
        assertCancel(past(), "T007")

        session(now.minusSeconds(3600), now.plusSeconds(3600))
        assertCancel(pending(), null)
        assertCancel(past(), "T007")

        sessions.deleteAll()
        session(now.plusSeconds(3600), now.plusSeconds(7200))
        assertCancel(past(), null)
        assertReconciled()
    }

    @Test
    fun `매도 취소는 예약 수량을 풀고 체결된 주문은 취소할 수 없다`() {
        account(1)
        val filled = buy(1, 1_000)
        accept(filled)
        bar("AAA", T0.plusSeconds(60), "10")
        engine.fill(later)

        assertCancel(sell(1, "1", at = Instant.now().plusSeconds(30)), null)
        assertThat(positions(1).single().reservedQuantity.signum()).isZero()
        assertThatThrownBy { tradingService.cancelOrder(1, filled.clientOrderId) }.hasMessage("대기 중인 주문만 취소할 수 있습니다.")
        assertThatThrownBy { tradingService.cancelOrder(1, UUID.randomUUID()) }.hasMessage("주문을 찾을 수 없습니다.")
        assertReconciled()
    }

    // 지정한 시각에 취소를 누른다
    private fun cancelAt(command: OrderCommand, at: Instant) = inTx {
        val service = TradingService(
            repository, orderIntake, sessions, Clock.fixed(at, ZoneOffset.UTC),
            symbolCache, reports, fills, TradingProperties(), minuteBars, transactionManager,
        )
        service.cancelOrder(command.accountId, command.clientOrderId)
    }

    private fun order(acceptedAt: String, eligibleFrom: String): OrderCommand =
        buy(1, 100).copy(clientOrderId = UUID.randomUUID(), acceptedAt = et(acceptedAt), eligibleFrom = et(eligibleFrom))
            .also { accept(it) }

    // 2026년 12월 뉴욕 시각(UTC-5)
    private fun et(dayAndTime: String): Instant = Instant.parse("2026-12-$dayAndTime-05:00")

    private fun tradingDay(day: Int) = session(et("${day}T09:30:00"), et("${day}T16:00:00"))

    private fun assertDeadlinePassed(command: OrderCommand, at: String) {
        assertThatThrownBy { cancelAt(command, et(at)) }
            .isInstanceOfSatisfying(BusinessException::class.java) { assertThat(it.errorCode.code).isEqualTo("T007") }
    }

    @Test
    fun `장중 주문의 취소 마감은 장이 끝나고 다음 거래일이 있어도 다시 열리지 않는다`() {
        account(1)
        tradingDay(21)
        tradingDay(22)
        val inSession = order("21T15:49:30", "21T15:34:00")

        assertDeadlinePassed(inSession, "21T15:55:00")
        assertDeadlinePassed(inSession, "21T16:05:00")
        assertReconciled()
    }

    @Test
    fun `금요일 장 마감 뒤 주문은 월요일 개장 전까지 취소할 수 있다`() {
        account(1)
        tradingDay(18)
        tradingDay(21)
        fun friday() = order("18T16:20:00", "18T16:05:00")

        assertThat(cancelAt(friday(), et("19T12:00:00")).status.name).isEqualTo("CANCELLED")
        assertThat(cancelAt(friday(), et("21T09:45:59")).status.name).isEqualTo("CANCELLED")
        assertDeadlinePassed(friday(), "21T09:46:00")
        assertReconciled()
    }

    @Test
    fun `체결 가능 시각이 마감 시각이면 다음 개장 전까지 취소할 수 있다`() {
        account(1)
        tradingDay(21)
        tradingDay(22)
        fun atClose() = order("21T16:15:30", "21T16:00:00")

        assertThat(cancelAt(atClose(), et("22T09:45:59")).status.name).isEqualTo("CANCELLED")
        assertDeadlinePassed(atClose(), "22T09:46:00")
        assertReconciled()
    }

    @Test
    fun `계좌 조회는 보유가 없거나 여럿이어도 정확하다`() {
        account(1, 2)
        accept(buy(2, 1_000, "BBB"), buy(2, 1_000, "AAA"))
        bar("AAA", T0.plusSeconds(60), "10")
        bar("BBB", T0.plusSeconds(60), "20")
        engine.fill(later)
        accept(sell(2, "0.25", "BBB"), buy(2, 500, "ZZZ"))

        val empty = tradingService.getAccount(1)
        val held = tradingService.getAccount(2)

        assertThat(empty.cashAvailableCents to empty.cashReservedCents).isEqualTo(100_000L to 0L)
        assertThat(empty.positions).isEmpty()
        assertThat(held.cashAvailableCents to held.cashReservedCents).isEqualTo(97_500L to 500L)
        assertThat(held.positions.map { listOf(it.symbol, it.quantity.toString(), it.reservedQuantity.toString()) })
            .containsExactly(listOf("AAA", "1.000000", "0.000000"), listOf("BBB", "0.500000", "0.250000"))
        assertThatThrownBy { tradingService.getAccount(9) }.hasMessage("모의투자 계좌가 없습니다.")
    }

    private fun minuteBar(at: Instant) = MinuteBarRow(
        "AAA", at, BigDecimal("10"), BigDecimal("12.5"), BigDecimal("9.25"), BigDecimal("11"), 700,
    )

    private fun barsOf(query: String = "", symbol: String = "AAA"): JsonNode =
        send(1, get("/api/trading/quotes/$symbol/bars$query")).tree()["data"]

    private fun JsonNode.times() = this["bars"].map { Instant.parse(it["barAt"].asText()) }

    @Test
    fun `분봉은 최근 거래일 수만큼 오래된 봉부터 준다`() {
        val now = Instant.now().truncatedTo(ChronoUnit.SECONDS)
        fun daysAgo(days: Long) = now.minus(days, ChronoUnit.DAYS)
        // 거래일 사이의 빈 날은 휴장이다. 아직 개장하지 않은 거래일은 세지 않는다
        val opens = listOf(20L, 17, 14, 11, 10, 7, 4).map(::daysAgo)
        (opens + daysAgo(-1)).forEach { session(it, it.plusSeconds(3600)) }
        val times = opens.map { it.plusSeconds(60) }
        minuteBars.upsertAll(times.reversed().map(::minuteBar))

        val two = barsOf("?days=2", "aaa")
        assertThat(two["symbol"].asText()).isEqualTo("AAA")
        assertThat(two["days"].asInt()).isEqualTo(2)
        assertThat(two.times()).containsExactlyElementsOf(times.takeLast(2))
        val first = two["bars"][0]
        assertThat(listOf("open", "high", "low", "close", "volume").map { first[it].asDouble() })
            .containsExactly(10.0, 12.5, 9.25, 11.0, 700.0)
        listOf("" to 5, "?days=100" to 5, "?days=0" to 1, "?days=-3" to 1).forEach { (query, days) ->
            val data = barsOf(query)
            assertThat(data["days"].asInt()).`as`(query).isEqualTo(days)
            assertThat(data.times()).`as`(query).containsExactlyElementsOf(times.takeLast(days))
        }
        assertThat(barsOf(symbol = "BBB")["bars"]).isEmpty()

        assertThat(send(null, get("/api/trading/quotes/AAA/bars")).status).isEqualTo(401)
        listOf("A_B", "A".repeat(17)).forEach {
            assertThat(send(1, get("/api/trading/quotes/$it/bars")).status).`as`(it).isEqualTo(400)
        }
    }

    @Test
    fun `거래일 자료가 없으면 분봉은 달력 기준 최근 일수만큼 준다`() {
        val now = Instant.now().truncatedTo(ChronoUnit.SECONDS)
        val recent = now.minus(12, ChronoUnit.HOURS)
        minuteBars.upsertAll(listOf(minuteBar(now.minus(36, ChronoUnit.HOURS)), minuteBar(recent)))

        assertThat(barsOf("?days=1").times()).containsExactly(recent)
    }

    @Test
    fun `개장 직후 첫 봉이 오기 전에는 직전 거래일 분봉을 준다`() {
        val now = Instant.now().truncatedTo(ChronoUnit.SECONDS)
        val today = LocalDate.ofInstant(now, ZoneOffset.UTC)
        val previousOpen = now.minus(1, ChronoUnit.DAYS)
        val open = now.minus(5, ChronoUnit.MINUTES)
        // 자정 직후에 돌려도 거래일이 겹치지 않게 날짜를 직접 준다
        sessions.save(MarketSession(today.minusDays(1), previousOpen, previousOpen.plusSeconds(3600)))
        sessions.save(MarketSession(today, open, open.plusSeconds(3600)))
        val previousBar = previousOpen.plusSeconds(60)
        minuteBars.upsertAll(listOf(minuteBar(previousBar)))

        assertThat(barsOf("?days=1").times()).containsExactly(previousBar)
    }

    private fun accountData(userId: Long) = send(userId, get("/api/trading/account")).tree()["data"]

    private fun JsonNode.totals() =
        listOf("totalCostCents", "totalMarketValueCents", "totalUnrealizedPnlCents", "totalEquityCents")
            .map { this[it].let { node -> if (node.isNull) null else node.asLong() } }

    @Test
    fun `계좌 조회는 남은 lot 원가와 최신 시세로 평가한다`() {
        val user = signUp()
        val opened = send(user, json("/api/trading/account", """{"initialCashCents":100000}""")).tree()["data"]
        assertThat(opened.totals()).containsExactly(0L, 0L, 0L, 100_000L)
        assertThat(accountData(user).totals()).containsExactly(0L, 0L, 0L, 100_000L)

        fun fillAt(at: Instant, symbol: String, price: String) {
            bar(symbol, at.plusSeconds(60), price)
            engine.fill(at.plusSeconds(600))
        }
        accept(buy(user, 1_000, "AAA"), buy(user, 1_000, "BBB"))
        bar("BBB", T0.plusSeconds(60), "20")
        fillAt(T0, "AAA", "10")
        val t1 = T0.plusSeconds(1800)
        accept(buy(user, 1_000, "AAA", t1))
        fillAt(t1, "AAA", "20")
        val t2 = T0.plusSeconds(3600)
        // 먼저 산 lot(1주, 1000센트)을 다 팔고 다음 lot(0.5주, 1000센트)의 절반을 판다
        accept(sell(user, "1.25", "AAA", t2))
        fillAt(t2, "AAA", "12")
        bar("AAA", t2.plusSeconds(120), "14")
        jdbc.update("DELETE FROM minute_bar WHERE symbol = 'BBB'")

        val missing = accountData(user)
        val (aaa, bbb) = missing["positions"].toList()
        assertThat(aaa["remainingCostCents"].asLong()).isEqualTo(500)
        assertThat(aaa["avgCostPrice"].asDouble()).isEqualTo(20.0)
        assertThat(aaa["currentPrice"].asDouble()).isEqualTo(14.0)
        assertThat(aaa["marketValueCents"].asLong()).isEqualTo(350)
        assertThat(aaa["unrealizedPnlCents"].asLong()).isEqualTo(-150)
        assertThat(aaa["returnRate"].asDouble()).isEqualTo(-0.3)
        assertThat(bbb["remainingCostCents"].asLong()).isEqualTo(1_000)
        assertThat(bbb["avgCostPrice"].asDouble()).isEqualTo(20.0)
        listOf("currentPrice", "marketValueCents", "unrealizedPnlCents", "returnRate")
            .forEach { assertThat(bbb[it].isNull).`as`(it).isTrue() }
        assertThat(missing.totals()).containsExactly(1_500L, null, null, null)

        bar("BBB", t2.plusSeconds(120), "30")
        assertThat(accountData(user).totals()).containsExactly(1_500L, 1_850L, 350L, 100_350L)

        jdbc.update(
            "INSERT INTO trading_symbol_halt (symbol, reason, detected_at, detected_date) VALUES ('AAA', 'SPLIT_SUSPECTED', now(), '2026-12-22')",
        )
        val halted = accountData(user)
        val (stopped, running) = halted["positions"].toList()
        assertThat(stopped["halted"].asBoolean()).isTrue()
        assertThat(stopped["remainingCostCents"].asLong()).isEqualTo(500)
        listOf("currentPrice", "marketValueCents", "unrealizedPnlCents", "returnRate")
            .forEach { assertThat(stopped[it].isNull).`as`(it).isTrue() }
        assertThat(running["halted"].asBoolean()).isFalse()
        assertThat(running["marketValueCents"].asLong()).isEqualTo(1_500)
        assertThat(halted.totals()).containsExactly(1_500L, null, null, null)
        val report = send(user, get("/api/trading/signal-report")).tree()["data"]
        assertThat(report["summary"]["unrealizedPnlCents"].asLong()).isEqualTo(500)

        fills.releaseHalt("AAA")
        assertThat(accountData(user).totals()).containsExactly(1_500L, 1_850L, 350L, 100_350L)
        // 예약 현금도 자산에 들어간다
        accept(buy(user, 1_000, "AAA", t2.plusSeconds(1800)))
        val reserved = accountData(user)
        assertThat(reserved["cashReservedCents"].asLong()).isEqualTo(1_000)
        assertThat(reserved["totalEquityCents"].asLong()).isEqualTo(100_350)
        assertReconciled()
    }
}
