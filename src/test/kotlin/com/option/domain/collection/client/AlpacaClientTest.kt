package com.option.domain.collection.client

import com.fasterxml.jackson.databind.ObjectMapper
import com.option.domain.collection.job.Job
import com.option.domain.collection.service.RunContext
import com.option.domain.collection.service.StageFailure
import com.option.domain.collection.vo.DiskRule
import com.option.domain.collection.vo.FailureCategory
import com.option.global.apiPayLoad.error.CollectionErrorCode
import com.option.global.apiPayLoad.exception.BusinessException
import com.option.global.properties.AlpacaProperties
import com.option.support.FakeHttpApi
import com.option.support.FakeHttpApi.Reply
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.http.client.SimpleClientHttpRequestFactory
import org.springframework.web.client.HttpClientErrorException
import org.springframework.web.client.RestClient
import java.time.Clock
import java.time.Duration
import java.time.LocalDate

// 실제 Alpaca 호출 없이 로컬 가짜 서버로 재시도 예산과 스냅샷 창을 검증한다
class AlpacaClientTest {
    private val api = FakeHttpApi()
    private val path = "/v2/test"
    private val job = object : Job {
        override val background = false
        override val diskRule = DiskRule.NONE
        override val name = "snapshot"
        override fun run(context: RunContext) = Unit
    }

    @AfterEach
    fun reset() = api.reset()

    private fun client(
        interval: Duration = Duration.ZERO,
        readTimeoutMillis: Int? = null,
        rateLimitWait: Duration = Duration.ZERO,
        clock: Clock = Clock.systemUTC(),
    ): AlpacaClient {
        val builder = RestClient.builder()
        if (readTimeoutMillis != null) {
            builder.requestFactory(SimpleClientHttpRequestFactory().apply { setReadTimeout(readTimeoutMillis) })
        }
        val properties = AlpacaProperties(
            "k", "s", interval, dataUrl = api.url, tradingUrl = api.url,
            rateLimitWait = rateLimitWait, retryBackoff = Duration.ofMillis(1),
        )
        val registry = SimpleMeterRegistry()
        return AlpacaClient(
            builder, properties, AlpacaRateGate(properties, registry), ObjectMapper(), registry, clock,
        )
    }

    private fun context() = RunContext(job, LocalDate.of(2026, 11, 2), java.time.Instant.now())

    private fun repeat(status: Int, times: Int) = repeat(times) { api.once(path, Reply(status)) }

    @Test
    fun `503 뒤 성공하면 두 번 호출하고 복구로 표시한다`() {
        api.once(path, Reply(503))
        api.on(path, Reply(body = "{}"))
        val context = context()
        context.startUnit()

        client().getData(context, "t", path, emptyMap())

        assertThat(api.calls(path)).isEqualTo(2)
        assertThat(context.unitRetried()).isTrue()
    }

    @Test
    fun `읽기 타임아웃은 한 번 다시 불러 복구하고 복구로 표시한다`() {
        api.once(path, Reply(body = "{}", delayMillis = 600))
        api.on(path, Reply(body = "{}"))
        val context = context()
        context.startUnit()

        client(readTimeoutMillis = 150).getData(context, "t", path, emptyMap())

        assertThat(api.calls(path)).isEqualTo(2)
        assertThat(context.unitRetried()).isTrue()
    }

    @Test
    fun `타임아웃이 계속되면 최초 호출 뒤 두 번만 다시 부르고 TIMEOUT으로 남긴다`() {
        api.on(path, Reply(body = "{}", delayMillis = 400))

        assertThatThrownBy { client(readTimeoutMillis = 100).getData(context(), "t", path, emptyMap()) }
            .isInstanceOfSatisfying(StageFailure::class.java) {
                assertThat(it.attempts).isEqualTo(3)
                assertThat(FailureCategory.of(it)).isEqualTo(FailureCategory.TIMEOUT)
            }
        assertThat(api.calls(path)).isEqualTo(3)
    }

    @Test
    fun `빈 본문은 파싱 오류로 거부하고 정상 0건 응답은 받는다`() {
        val client = client()
        api.once(path, Reply(body = ""))
        api.once(path, Reply(body = "  \n"))
        repeat(2) {
            assertThatThrownBy { client.parse(context(), client.getData(context(), "t", path, emptyMap())) }
                .isInstanceOf(com.fasterxml.jackson.core.JsonProcessingException::class.java)
        }

        api.on(path, Reply(body = """{"bars":{},"next_page_token":null}"""))
        val zero = client.parse(context(), client.getData(context(), "t", path, emptyMap()))
        assertThat(zero.path("bars").isObject).isTrue()
    }

    @Test
    fun `5xx는 최초 호출 뒤 두 번만 다시 부르고 원인과 시도 수를 남긴다`() {
        repeat(503, 5)

        assertThatThrownBy { client().getData(context(), "t", path, emptyMap()) }
            .isInstanceOfSatisfying(StageFailure::class.java) {
                assertThat(it.attempts).isEqualTo(3)
                assertThat(FailureCategory.of(it)).isEqualTo(FailureCategory.SERVER_ERROR)
            }
        assertThat(api.calls(path)).isEqualTo(3)
    }

    @Test
    fun `429는 최대 일곱 번 다시 부른다`() {
        repeat(429, 12)

        assertThatThrownBy { client().getData(context(), "t", path, emptyMap()) }
            .isInstanceOfSatisfying(StageFailure::class.java) {
                assertThat(it.attempts).isEqualTo(8)
                assertThat(FailureCategory.of(it)).isEqualTo(FailureCategory.RATE_LIMIT)
            }
        assertThat(api.calls(path)).isEqualTo(8)
    }

    @Test
    fun `429와 503이 번갈아 나와도 원인별 예산을 초기화하지 않는다`() {
        repeat(5) { api.once(path, Reply(429)); api.once(path, Reply(503)) }

        assertThatThrownBy { client().getData(context(), "t", path, emptyMap()) }.isInstanceOf(StageFailure::class.java)

        // 429 3번, 503 3번째에서 5xx 예산(2회)이 소진된다
        assertThat(api.calls(path)).isEqualTo(6)
    }

    @Test
    fun `지정하지 않은 5xx와 4xx는 다시 부르지 않는다`() {
        api.once(path, Reply(501))
        assertThatThrownBy { client().getData(context(), "t", path, emptyMap()) }.isNotInstanceOf(StageFailure::class.java)
        assertThat(api.calls(path)).isEqualTo(1)

        api.reset()
        api.once(path, Reply(400))
        assertThatThrownBy { client().getData(context(), "t", path, emptyMap()) }.isInstanceOf(HttpClientErrorException::class.java)
        assertThat(api.calls(path)).isEqualTo(1)
    }

    @Test
    fun `재시도 뒤 비재시도 오류가 나면 누적 시도 수와 단계를 보존한다`() {
        api.once(path, Reply(503))
        api.once(path, Reply(400))

        assertThatThrownBy { client().getData(context(), "t", path, emptyMap(), page = 2) }
            .isInstanceOfSatisfying(StageFailure::class.java) {
                assertThat(it.stage).isEqualTo("t p2")
                assertThat(it.attempts).isEqualTo(2)
                assertThat(FailureCategory.of(it)).isEqualTo(FailureCategory.CLIENT_ERROR)
            }
        assertThat(api.calls(path)).isEqualTo(2)
    }

    @Test
    fun `로그 키는 명시 종목과 underlying_symbols와 symbols 묶음을 모두 식별한다`() {
        val client = client()
        val context = context()

        assertThat(client.logKey(context, "snapshots", emptyMap(), 0, symbol = "AAPL")).contains("symbol=AAPL")
        assertThat(client.logKey(context, "contracts", mapOf("underlying_symbols" to "MSFT"), 0)).contains("symbol=MSFT")
        assertThat(client.logKey(context, "stock_bars_raw", mapOf("symbols" to "AAPL,MSFT"), 0)).contains("symbol=AAPL+2")
        assertThat(client.logKey(context, "calendar", emptyMap(), 0)).contains("symbol=-")
    }

    @Test
    fun `응답을 읽다 끊긴 RestClientException은 NETWORK이고 SSL·JSON·타임아웃이 먼저다`() {
        fun of(cause: Throwable) = FailureCategory.of(org.springframework.web.client.RestClientException("x", cause))
        assertThat(of(java.io.EOFException())).isEqualTo(FailureCategory.NETWORK)
        assertThat(of(java.net.SocketException("Connection reset"))).isEqualTo(FailureCategory.NETWORK)
        assertThat(of(javax.net.ssl.SSLException("x"))).isEqualTo(FailureCategory.CLIENT_ERROR)
        assertThat(of(com.fasterxml.jackson.core.JsonParseException(null, "x"))).isEqualTo(FailureCategory.PARSE)
        assertThat(of(java.net.SocketTimeoutException())).isEqualTo(FailureCategory.TIMEOUT)
        // 파일 오류는 RestClientException이 아니면 NETWORK가 아니다
        assertThat(FailureCategory.of(java.io.IOException("disk"))).isEqualTo(FailureCategory.OTHER)
    }

    @Test
    fun `429 대기가 남은 시간보다 길어도 실제 마감으로 분류하지 않는다`() {
        val now = java.time.Instant.parse("2026-11-03T14:29:55Z")
        val client = client(rateLimitWait = Duration.ofSeconds(10), clock = Clock.fixed(now, java.time.ZoneOffset.UTC))
        val context = context().apply { deadline = now.plusSeconds(5) }
        api.once(path, Reply(429))
        assertThatThrownBy { client.getData(context, "t", path, emptyMap()) }
            .isInstanceOfSatisfying(BusinessException::class.java) {
                assertThat(FailureCategory.of(it)).isEqualTo(FailureCategory.RETRY_WOULD_EXCEED_WINDOW)
            }
        assertThat(api.calls(path)).isEqualTo(1)
        assertThat(context.unitRetried()).isFalse()
    }

    @Test
    fun `503 두 번 뒤 429 대기가 남은 창보다 길면 누적 시도 수와 페이지 단계를 보존한다`() {
        val now = java.time.Instant.parse("2026-11-03T14:29:55Z")
        val client = client(rateLimitWait = Duration.ofSeconds(10), clock = Clock.fixed(now, java.time.ZoneOffset.UTC))
        val context = context().apply { deadline = now.plusSeconds(5) }
        api.once(path, Reply(503))
        api.once(path, Reply(503))
        api.once(path, Reply(429))

        assertThatThrownBy { client.getData(context, "t", path, emptyMap(), page = 1) }
            .isInstanceOfSatisfying(StageFailure::class.java) {
                assertThat(it.stage).isEqualTo("t p1")
                assertThat(it.attempts).isEqualTo(3)
                assertThat(FailureCategory.of(it)).isEqualTo(FailureCategory.RETRY_WOULD_EXCEED_WINDOW)
            }
        assertThat(api.calls(path)).isEqualTo(3)
    }

    @Test
    fun `재시도 반복 시작이나 게이트 대기 뒤 창이 닫히면 실제 HTTP 시도 수와 단계를 보존한다`() {
        val start = java.time.Instant.parse("2026-11-03T14:29:50Z")
        val deadline = start.plusSeconds(10)
        // 반복 1(창2회+대기창1회=3), 반복 2(창2회+대기창1회=6) 이후 7번째(반복 시작)와 8번째(게이트 뒤)에서 각각 마감시킨다
        for (closeAtCheck in listOf(7, 8)) {
            api.reset()
            api.once(path, Reply(503))
            api.once(path, Reply(503))
            api.on(path, Reply(body = "{}"))
            var checks = 0
            val steppingClock = object : Clock() {
                override fun getZone() = java.time.ZoneOffset.UTC
                override fun withZone(zone: java.time.ZoneId) = this
                override fun instant() = if (++checks >= closeAtCheck) deadline else start
            }
            val context = context().apply { this.deadline = deadline }

            assertThatThrownBy { client(clock = steppingClock).getData(context, "t", path, emptyMap(), page = 2) }
                .isInstanceOfSatisfying(StageFailure::class.java) {
                    assertThat(it.stage).isEqualTo("t p2")
                    assertThat(it.attempts).isEqualTo(2)
                    assertThat(FailureCategory.of(it)).isEqualTo(FailureCategory.WINDOW_CLOSED)
                }
            assertThat(api.calls(path)).isEqualTo(2)
        }
    }

    @Test
    fun `창이 이미 닫혔으면 요청하지 않는다`() {
        val context = context().apply { deadline = java.time.Instant.now().minusSeconds(1) }

        assertThatThrownBy { client().getData(context, "t", path, emptyMap()) }.isInstanceOfSatisfying(BusinessException::class.java) {
            assertThat(it.errorCode).isEqualTo(CollectionErrorCode.SNAPSHOT_WINDOW_CLOSED)
        }
        assertThat(api.calls(path)).isZero()
    }

    @Test
    fun `호출 제한 대기 중에 창이 닫히면 대기가 끝난 뒤 요청하지 않는다`() {
        api.on(path, Reply(body = "{}"))
        // 두 번째 호출은 게이트에서 400ms 기다리는 동안 창이 닫힌다
        val client = client(Duration.ofMillis(400))
        val context = context().apply { deadline = java.time.Instant.now().plusMillis(200) }

        client.getData(context, "t", path, emptyMap())
        assertThatThrownBy { client.getData(context, "t", path, emptyMap()) }.isInstanceOfSatisfying(BusinessException::class.java) {
            assertThat(it.errorCode).isEqualTo(CollectionErrorCode.SNAPSHOT_WINDOW_CLOSED)
        }
        assertThat(api.calls(path)).isEqualTo(1)
    }
}
