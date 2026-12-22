package com.option.domain.collection.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.option.domain.collection.vo.FailureCategory
import com.option.domain.collection.vo.RunStatus
import com.option.global.properties.SlackProperties
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Component
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

// 일일 잡이 PARTIAL/FAILED로 끝났을 때 Slack으로 요약 한 건을 보낸다. 실패해도 예외를 밖으로 내지 않는다.
@Component
class SlackJobNotifier(
    private val webhookUrl: String,
    private val timeout: Duration = Duration.ofSeconds(3),
) {
    @Autowired
    constructor(properties: SlackProperties) : this(properties.jobWebhookUrl, properties.timeout)
    private val logger = LoggerFactory.getLogger(javaClass)
    private val http = HttpClient.newBuilder().connectTimeout(timeout).build()

    // webhook URL과 응답 본문은 로그에 남기지 않는다. 상태 코드와 예외 종류만 남긴다
    fun notify(context: RunContext, result: JobResult, duration: Duration) {
        if (webhookUrl.isBlank() || result.status == RunStatus.SUCCESS) return
        try {
            val request = HttpRequest.newBuilder(URI.create(webhookUrl.trim()))
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(mapOf("text" to text(context, result, duration)))))
                .build()
            // HttpRequest.timeout은 응답 헤더까지만 제한하므로 본문 수신 완료까지 전체 제한 시간을 둔다
            val future = http.sendAsync(request, HttpResponse.BodyHandlers.discarding())
            val status = try {
                future.get(timeout.toNanos(), TimeUnit.NANOSECONDS).statusCode()
            } catch (e: TimeoutException) {
                future.cancel(true)
                throw e
            } catch (e: InterruptedException) {
                future.cancel(true)
                throw e
            }
            if (status !in 200..299) logger.warn("runId={} Slack 알림 실패 status={}", context.runId, status)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            logger.warn("runId={} Slack 알림 중 인터럽트", context.runId)
        } catch (e: ExecutionException) {
            val cause = e.cause ?: e
            logger.warn("runId={} Slack 알림 실패 {}", context.runId, cause.javaClass.simpleName)
        } catch (e: Exception) {
            logger.warn("runId={} Slack 알림 실패 {}", context.runId, e.javaClass.simpleName)
        }
    }

    internal fun text(context: RunContext, result: JobResult, duration: Duration): String {
        val top = context.failures.sortedByDescending { it.impact }.take(5)
            .joinToString("\n") { "• ${it.unit}/${it.stage ?: "-"}/${it.category}/${it.attempts}회/영향 ${it.impact}" }
        // 복구 시간이 지난 스냅샷은 최신 시세로 과거를 채우지 않으므로 재실행을 권하지 않는다
        val advice = when {
            result.reason == FailureCategory.WINDOW_CLOSED -> "복구 시간이 지나 재실행하지 않음. runId로 로그만 확인"
            result.status == RunStatus.FAILED -> "잡이 실패했으니 runId로 로그를 확인하고 해당 거래일 잡을 수동 재실행"
            else -> "일부만 실패했으니 runId로 실패 단위를 확인하고 누락이 필요하면 해당 거래일 잡을 수동 재실행"
        }
        return "[${result.status}] job=${context.job.name} session=${context.session} trigger=${context.trigger} runId=${context.runId}\n" +
            "reason=${result.reason} 성공=${context.symbolsOk} 복구=${context.symbolsRecovered} 실패=${context.symbolsFailed} " +
            "부가실패=${context.auxFailed} 소요=${duration.toSeconds()}s\n" +
            (if (top.isEmpty()) "" else "$top\n") +
            "전체 목록은 runId로 로그 검색. 조치: $advice"
    }
}

private val mapper = ObjectMapper()
