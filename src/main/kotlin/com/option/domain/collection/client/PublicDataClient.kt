package com.option.domain.collection.client

import com.option.domain.collection.service.RunContext
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Timer
import org.springframework.http.client.JdkClientHttpRequestFactory
import org.springframework.stereotype.Component
import org.springframework.web.client.RestClient
import org.springframework.web.util.UriComponentsBuilder
import java.net.URLEncoder
import java.net.http.HttpClient
import java.nio.charset.StandardCharsets
import java.time.Clock
import java.time.Duration

// 공공 데이터 수집
@Component
class PublicDataClient(
    restClientBuilder: RestClient.Builder,
    private val meterRegistry: MeterRegistry,
    private val clock: Clock,
) {
    private val restClient: RestClient = restClientBuilder.build()

    // 브라우저와 같은 HTTP/2와 Origin 등 제한 헤더 전송이 필요한 엔드포인트용 클라이언트
    private val http2RestClient: RestClient = restClientBuilder.clone()
        .requestFactory(
            JdkClientHttpRequestFactory(
                HttpClient.newBuilder()
                    .version(HttpClient.Version.HTTP_2)
                    .connectTimeout(Duration.ofSeconds(10))
                    .build(),
            ).apply { setReadTimeout(Duration.ofSeconds(30)) },
        )
        .build()

    fun get(
        context: RunContext,
        endpoint: String,
        url: String,
        logParams: Map<String, String> = emptyMap(),
        secretParams: Map<String, String> = emptyMap(),
        headers: Map<String, String> = emptyMap(),
        http2: Boolean = false,
    ): RawResponse {
        val builder = UriComponentsBuilder.fromUriString(url)
        for ((key, value) in logParams + secretParams) {
            builder.queryParam(key, URLEncoder.encode(value, StandardCharsets.UTF_8))
        }
        val uri = builder.build(true).toUri()
        val client = if (http2) http2RestClient else restClient
        val timer = Timer.builder("option.http").tag("endpoint", endpoint).publishPercentileHistogram().register(meterRegistry)
        val body = timer.recordCallable {
            client.get()
                .uri(uri)
                .headers { target -> headers.forEach { (key, value) -> target.set(key, value) } }
                .retrieve()
                .body(ByteArray::class.java)
        } ?: ByteArray(0)
        return RawResponse(endpoint, logParams, body, clock.instant())
    }
}
