package com.option.domain.collection.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.option.domain.collection.job.Job
import com.option.domain.collection.vo.DiskRule
import com.option.domain.collection.vo.FailureCategory
import com.option.domain.collection.vo.RunStatus
import com.sun.net.httpserver.HttpServer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class SlackJobNotifierTest {
    private val bodies = CopyOnWriteArrayList<String>()
    private var delayMs = 0L
    private var bodyLatch: CountDownLatch? = null
    private var code = 200
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/hook") { ex ->
            bodies += ex.requestBody.readBytes().decodeToString()
            if (delayMs > 0) Thread.sleep(delayMs)
            val latch = bodyLatch
            if (latch != null) {
                runCatching {
                    ex.sendResponseHeaders(code, 10)
                    ex.responseBody.flush()
                    latch.await(5, TimeUnit.SECONDS)
                }
            } else {
                runCatching { ex.sendResponseHeaders(code, -1) }
            }
            ex.close()
        }
        start()
    }
    private val url = "http://127.0.0.1:${server.address.port}/hook"

    private val job = object : Job {
        override val background = false
        override val diskRule = DiskRule.NONE
        override val name = "snapshot"
        override fun run(context: RunContext) {}
    }
    private val context = RunContext(job, LocalDate.of(2026, 11, 13), Instant.now()).apply {
        symbolsOk = 1
        symbolsFailed = 1
        addFailure(UnitFailure("AAPL", true, "page2", FailureCategory.TIMEOUT, 3, 1, "api_key=SECRET"))
    }
    private val partial = JobResult(context.runId, RunStatus.PARTIAL, FailureCategory.TIMEOUT)

    @AfterEach
    fun stop() = server.stop(0)

    @Test
    fun `PARTIAL이면 runId와 실패 단위를 담아 한 번 보낸다`() {
        SlackJobNotifier(url).notify(context, partial, Duration.ofSeconds(5))

        assertThat(bodies).hasSize(1)
        assertThat(bodies[0]).contains(context.runId.toString(), "AAPL", "TIMEOUT").doesNotContain("SECRET")
    }

    @Test
    fun `따옴표 역슬래시 제어문자가 있어도 유효한 JSON이고 trigger와 후속 조치를 담는다`() {
        context.addFailure(UnitFailure("A\"B\\C\u0001\n\t", true, null, FailureCategory.OTHER, 1, 9, null))

        SlackJobNotifier(url).notify(context, partial, Duration.ZERO)
        SlackJobNotifier(url).notify(context, JobResult(context.runId, RunStatus.FAILED, FailureCategory.OTHER), Duration.ZERO)

        val texts = bodies.map { ObjectMapper().readTree(it).get("text").asText() }
        assertThat(texts[0]).contains("A\"B\\C\u0001\n\t", "trigger=SCHEDULED", "일부만 실패")
        assertThat(texts[1]).contains("잡이 실패", "수동 재실행")
    }

    @Test
    fun `실패 단위에 영향 수를 보이고 복구 시간이 끝난 실패에는 재실행을 권하지 않는다`() {
        context.addFailure(UnitFailure("JOB", false, null, FailureCategory.WINDOW_CLOSED, 1, 42, null))

        SlackJobNotifier(url).notify(context, JobResult(context.runId, RunStatus.FAILED, FailureCategory.WINDOW_CLOSED), Duration.ZERO)

        val text = ObjectMapper().readTree(bodies[0]).get("text").asText()
        assertThat(text).contains("영향 42", "재실행하지 않음").doesNotContain("수동 재실행")
    }

    @Test
    fun `URL이 비어 있거나 SUCCESS면 보내지 않는다`() {
        SlackJobNotifier("").notify(context, partial, Duration.ZERO)
        SlackJobNotifier(url).notify(context, JobResult(context.runId, RunStatus.SUCCESS, null), Duration.ZERO)

        assertThat(bodies).isEmpty()
    }

    @Test
    fun `전송이 500이거나 시간이 초과돼도 예외 없이 제한 시간 안에 돌아온다`() {
        code = 500
        SlackJobNotifier(url).notify(context, partial, Duration.ZERO)

        delayMs = 3000
        val started = System.nanoTime()
        SlackJobNotifier(url, Duration.ofMillis(200)).notify(context, partial, Duration.ZERO)

        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(2))
    }

    @Test
    fun `응답 헤더 뒤에 본문 전송이 멈춰도 제한 시간 안에 취소하고 돌아온다`() {
        val latch = CountDownLatch(1)
        bodyLatch = latch
        try {
            val started = System.nanoTime()
            SlackJobNotifier(url, Duration.ofMillis(200)).notify(context, partial, Duration.ZERO)

            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(2))
        } finally {
            latch.countDown()
        }
    }

    @Test
    fun `잘못된 URL이나 연결 불가도 예외를 내지 않는다`() {
        SlackJobNotifier("not a url").notify(context, partial, Duration.ZERO)
        server.stop(0)
        SlackJobNotifier(url).notify(context, partial, Duration.ZERO)
    }
}
