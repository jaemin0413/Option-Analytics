package com.option.domain.collection.client

import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.exc.MismatchedInputException
import com.option.domain.collection.service.RunContext
import com.option.domain.collection.service.StageFailure
import com.option.domain.collection.service.checkWindow
import com.option.domain.collection.vo.FailureCategory
import com.option.domain.collection.vo.causeChain
import com.option.global.apiPayLoad.exception.BusinessException
import com.option.global.properties.AlpacaProperties
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Timer
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.web.client.HttpClientErrorException
import org.springframework.web.client.HttpServerErrorException
import org.springframework.web.client.RestClient
import org.springframework.web.client.RestClientException
import org.springframework.web.util.UriComponentsBuilder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ThreadLocalRandom

data class RawResponse(
    val endpoint: String,
    val params: Map<String, String>,
    val body: ByteArray,
    val receivedAt: Instant,
)

// 분당 200회 한도
@Component
class AlpacaRateGate(alpacaProperties: AlpacaProperties, meterRegistry: MeterRegistry) {
    // 병렬일 때 한도 때문에 기다린 시간
    private val waitTimer = meterRegistry.timer("option.alpaca.gate.wait")
    private val intervalMillis = alpacaProperties.minCallInterval.toMillis()
    private var nextAllowed = 0L

    // 잠금 안에서는 내 차례 시각만 예약하고, 기다리는 건 잠금 밖에서 한다. 그래야 기다린 시간이 전부 지표에 잡힌다
    fun await() {
        val now = System.currentTimeMillis()
        val slot = synchronized(this) {
            val slot = maxOf(nextAllowed, now)
            nextAllowed = slot + intervalMillis
            slot
        }
        val wait = slot - now
        waitTimer.record(Duration.ofMillis(wait))
        if (wait > 0) Thread.sleep(wait)
    }
}

@Component
class AlpacaClient(
    restClientBuilder: RestClient.Builder,
    private val alpacaProperties: AlpacaProperties,
    private val gate: AlpacaRateGate,
    private val objectMapper: ObjectMapper,
    private val meterRegistry: MeterRegistry,
    private val clock: Clock,
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    private val restClient: RestClient = restClientBuilder
        .defaultHeader("APCA-API-KEY-ID", alpacaProperties.keyId)
        .defaultHeader("APCA-API-SECRET-KEY", alpacaProperties.secretKey)
        .build()

    // 시세 api 호출
    fun getData(
        context: RunContext,
        endpoint: String,
        path: String,
        params: Map<String, String>,
        page: Int = 0,
        symbol: String? = null,
    ): RawResponse = get(context, endpoint, page, symbol, alpacaProperties.dataUrl + path, params)

    // 트레이딩 api 호출
    fun getTrading(
        context: RunContext,
        endpoint: String,
        path: String,
        params: Map<String, String>,
        page: Int = 0,
        symbol: String? = null,
    ): RawResponse = get(context, endpoint, page, symbol, alpacaProperties.tradingUrl + path, params)

    fun forEachPage(
        context: RunContext,
        endpoint: String,
        path: String,
        params: Map<String, String>,
        trading: Boolean = false,
        symbol: String? = null,
        handle: (RawResponse, Int, JsonNode) -> Unit,
    ) {
        var token: String? = null
        var page = 0
        do {
            val current = if (token == null) params else params + ("page_token" to token)
            val response = if (trading) {
                getTrading(context, endpoint, path, current, page, symbol)
            } else {
                getData(context, endpoint, path, current, page, symbol)
            }
            val json = parse(context, response)
            handle(response, page, json)
            val nextToken = json.path("next_page_token")
            token = if (nextToken.isMissingNode || nextToken.isNull) null else nextToken.asText()
            page++
        } while (token != null)
    }

    // 파싱에 걸린 시간 측정
    fun parse(context: RunContext, response: RawResponse): JsonNode {
        val started = clock.millis()
        val json = objectMapper.readTree(response.body)
        // 빈 본문은 0건이 아니라 비정상 응답이다. 정상 0건은 {"bars":{}}처럼 본문이 있다
        if (json == null || json.isMissingNode || json.isNull) {
            throw MismatchedInputException.from(null as JsonParser?, JsonNode::class.java, "빈 응답 endpoint=${response.endpoint}")
        }
        val elapsed = clock.millis() - started
        meterRegistry.timer("option.parse", "endpoint", response.endpoint).record(Duration.ofMillis(elapsed))
        return json
    }

    // 한 페이지 호출. 429·타임아웃·통신 장애·지정한 5xx만 같은 페이지를 다시 부른다.
    // 예산은 원인별로 따로 세고 페이지 안에서 초기화하지 않는다. DB 작업은 여기 들어오지 않는다
    private fun get(context: RunContext, endpoint: String, page: Int, symbol: String?, url: String, params: Map<String, String>): RawResponse {
        val used = mutableMapOf<FailureCategory, Int>()
        var attempt = 0
        while (true) {
            checkWindow(context, endpoint, page, attempt)
            gate.await()
            // 게이트 대기 뒤에도 창이 닫혔을 수 있으니 실제 요청 직전에 다시 확인한다
            checkWindow(context, endpoint, page, attempt)
            attempt++
            try {
                val response = call(context, endpoint, url, params)
                if (attempt > 1) {
                    logger.info("{} attempt={} 재시도 끝에 복구", logKey(context, endpoint, params, page, symbol), attempt)
                }
                return response
            } catch (e: RestClientException) {
                val category = FailureCategory.of(e)
                val budget = retryBudget(e, category)
                    ?: throw if (attempt > 1) StageFailure("$endpoint p$page", attempt, e) else e
                // 타임아웃과 통신 장애는 예산 하나를 같이 쓴다
                val group = if (category == FailureCategory.NETWORK) FailureCategory.TIMEOUT else category
                val retry = used.merge(group, 1, Int::plus)!!
                if (retry > budget) {
                    logger.warn("{} attempt={} category={} cause={} 재시도 예산 소진", logKey(context, endpoint, params, page, symbol), attempt, category, causeOf(e))
                    throw StageFailure("$endpoint p$page", attempt, e)
                }
                val wait = if (category == FailureCategory.RATE_LIMIT) untilReset(e) else backoff(retry)
                checkWindow(context, endpoint, page, attempt, Duration.ofMillis(wait))
                context.noteRetry()
                meterRegistry.counter("option.alpaca.retry", "endpoint", endpoint, "category", category.name).increment()
                logger.warn(
                    "{} attempt={} category={} cause={} wait={}ms 뒤 다시 호출",
                    logKey(context, endpoint, params, page, symbol), attempt, category, causeOf(e), wait,
                )
                Thread.sleep(wait)
            }
        }
    }

    // 창 검사 실패 시 이미 여러 번 HTTP를 시도했다면 누적 시도 수와 페이지 단계를 보존한다
    private fun checkWindow(context: RunContext, endpoint: String, page: Int, attempts: Int, wait: Duration = Duration.ZERO) {
        try {
            context.checkWindow(clock, endpoint, wait)
        } catch (e: BusinessException) {
            throw if (attempts > 1) StageFailure("$endpoint p$page", attempts, e) else e
        }
    }

    // 로그용 식별 정보. 쿼리와 본문은 넣지 않고 종목은 첫 종목과 개수만 남긴다
    internal fun logKey(context: RunContext, endpoint: String, params: Map<String, String>, page: Int, symbol: String? = null): String {
        val raw = symbol?.takeIf { it.isNotBlank() } ?: params["symbols"] ?: params["underlying_symbols"]
        val symbols = raw?.split(",")?.filter { it.isNotBlank() }.orEmpty()
        val batch = if (symbols.isEmpty()) "-" else symbols.first() + (if (symbols.size > 1) "+${symbols.size}" else "")
        return "runId=${context.runId} job=${context.job.name} session=${context.session} trigger=${context.trigger} " +
            "endpoint=$endpoint symbol=$batch page=$page"
    }

    // 원인은 예외 종류와 상태 코드만 남긴다. 메시지에는 URL이나 본문이 들어갈 수 있다
    private fun causeOf(e: RestClientException): String {
        val root = e.causeChain().last()
        val status = (e as? org.springframework.web.client.RestClientResponseException)?.statusCode?.value()
        return root.javaClass.simpleName + (status?.let { "($it)" } ?: "")
    }

    // 재시도 횟수. null이면 다시 부르지 않는다. SSL 오류는 FailureCategory.of에서 이미 CLIENT_ERROR로 빠진다
    private fun retryBudget(e: RestClientException, category: FailureCategory): Int? = when (category) {
        FailureCategory.RATE_LIMIT -> RATE_LIMIT_RETRIES
        FailureCategory.TIMEOUT, FailureCategory.NETWORK -> TRANSIENT_RETRIES
        FailureCategory.SERVER_ERROR ->
            if (e is HttpServerErrorException && e.statusCode.value() in RETRY_STATUSES) TRANSIENT_RETRIES else null
        else -> null
    }

    // 1초, 2초 지수 백오프에 무작위 지연을 더한다
    private fun backoff(retry: Int): Long {
        val base = alpacaProperties.retryBackoff.toMillis() shl (retry - 1)
        return base + ThreadLocalRandom.current().nextLong(base / 2 + 1)
    }

    // X-Ratelimit-Reset(초 단위 epoch)까지 남은 시간. 헤더가 없으면 설정한 고정 대기
    private fun untilReset(e: RestClientException): Long {
        val reset = (e as? HttpClientErrorException)?.responseHeaders?.getFirst("X-Ratelimit-Reset")?.toLongOrNull()
            ?: return alpacaProperties.rateLimitWait.toMillis()
        val remaining = reset * 1000 - clock.millis()
        // 이미 지난 reset이면 0ms로 바로 다시 부르지 말고 설정한 고정 대기를 쓴다
        return if (remaining <= 0) alpacaProperties.rateLimitWait.toMillis() else remaining.coerceAtMost(60_000)
    }

    private fun call(context: RunContext, endpoint: String, url: String, params: Map<String, String>): RawResponse {
        val builder = UriComponentsBuilder.fromUriString(url)
        for ((key, value) in params) {
            builder.queryParam(key, URLEncoder.encode(value, StandardCharsets.UTF_8))
        }
        val uri = builder.build(true).toUri()
        val started = clock.millis()
        val body = httpTimer(endpoint).recordCallable {
            restClient.get().uri(uri).retrieve().body(ByteArray::class.java)
        } ?: ByteArray(0)
        val elapsed = clock.millis() - started
        logger.debug("job={} endpoint={} params={} ms={}", context.job.name, endpoint, params, elapsed)
        return RawResponse(endpoint, params, body, clock.instant())
    }

    private fun httpTimer(endpoint: String): Timer =
        Timer.builder("option.http").tag("endpoint", endpoint).publishPercentileHistogram().register(meterRegistry)

    private companion object {
        // 페이지 하나당 429 재시도 횟수
        const val RATE_LIMIT_RETRIES = 7

        // 페이지 하나당 타임아웃·통신 장애 합산, 5xx 각각의 재시도 횟수
        const val TRANSIENT_RETRIES = 2
        val RETRY_STATUSES = setOf(500, 502, 503, 504)
    }
}
