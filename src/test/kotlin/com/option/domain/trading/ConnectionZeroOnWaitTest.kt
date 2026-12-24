package com.option.domain.trading

import com.option.domain.trading.dto.OrderAcceptOutcome
import com.option.domain.trading.intake.OrderIntake
import com.option.global.security.jwt.JwtTokenProvider
import com.zaxxer.hikari.HikariDataSource
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

class ConnectionZeroOnWaitTest : TradingTestSupport() {
    @Autowired lateinit var mockMvc: MockMvc
    @Autowired lateinit var jwt: JwtTokenProvider
    @Autowired lateinit var dataSource: DataSource
    @MockitoBean lateinit var intake: OrderIntake

    // 스텁은 submit 안에서 막는다. 바로 미완료 future를 돌려주면 바깥에 트랜잭션이 생겨도 금방 끝나 잡히지 않는다
    @Test
    fun `접수 20건이 기다리는 동안 잡힌 DB 커넥션은 0개다`() {
        val entered = CountDownLatch(20)
        val release = CountDownLatch(1)
        doAnswer {
            entered.countDown()
            check(release.await(30, TimeUnit.SECONDS))
            CompletableFuture.completedFuture(OrderAcceptOutcome(OrderAcceptOutcome.Result.ACCOUNT_NOT_FOUND))
        }.whenever(intake).submit(any())
        val token = jwt.createAccessToken(1)
        val pool = Executors.newFixedThreadPool(20)
        // 수량 매수와 금액 매도는 접수 전에 최신가를 읽는다
        bar("AAA", T0, "10")
        val bodies = listOf(""""side":"BUY","amountCents":100""", """"side":"BUY","quantity":1""", """"side":"SELL","amountCents":100""")

        try {
            val requests = (1..20).map { n ->
                pool.submit<Int> {
                    val body = """{"clientOrderId":"${UUID.randomUUID()}","symbol":"AAA",${bodies[n % 3]}}"""
                    val started = mockMvc.perform(
                        post("/api/trading/orders").header(HttpHeaders.AUTHORIZATION, "Bearer $token")
                            .contentType(MediaType.APPLICATION_JSON).content(body),
                    ).andReturn()
                    mockMvc.perform(asyncDispatch(started)).andReturn().response.status
                }
            }
            assertThat(entered.await(20, TimeUnit.SECONDS)).`as`("20건 모두 intake까지 도달").isTrue()

            assertThat((dataSource as HikariDataSource).hikariPoolMXBean.activeConnections).isZero()

            release.countDown()
            assertThat(requests.map { it.get(30, TimeUnit.SECONDS) }).containsOnly(404)
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }
}
