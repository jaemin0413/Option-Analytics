package com.option.domain.collection.service

import com.option.domain.collection.job.Job
import com.option.domain.collection.vo.DiskRule
import com.option.domain.collection.vo.FailureCategory
import com.option.domain.collection.vo.RunStatus
import com.option.global.apiPayLoad.error.CollectionErrorCode
import com.option.global.apiPayLoad.exception.BusinessException
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.web.client.ResourceAccessException
import org.springframework.web.client.RestClientResponseException
import java.io.IOException
import java.net.SocketTimeoutException
import java.time.Clock
import java.time.Duration
import java.time.LocalDate
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class JobRunnerTest {
    private val registry = SimpleMeterRegistry()
    private val diskGuard = mock<DiskGuard> { on { isTooLow(any()) } doReturn false }
    private val runner = JobRunner(mock(), diskGuard, registry, Clock.systemUTC())

    private val job = object : Job {
        override val background = false
        override val diskRule = DiskRule.NONE
        override val name = "sample"
        override fun run(context: RunContext) {}
    }

    @Test
    fun `작업 시간을 결과별로 나누고 적재 행 수를 센다`() {
        runner.execute(runner.start(job, LocalDate.of(2026, 11, 13))) { it.rowsWritten = 10 }
        runner.execute(runner.start(job, LocalDate.of(2026, 11, 13))) { it.symbolsOk = 1; it.symbolsFailed = 1 }
        runner.execute(runner.start(job, LocalDate.of(2026, 11, 13))) { error("boom") }

        listOf("success", "partial", "failed").forEach { result ->
            assertThat(registry.get("option.job").tag("result", result).timer().count()).isEqualTo(1)
        }
        assertThat(registry.get("option.rows").tag("job", "sample").counter().count()).isEqualTo(10.0)
    }

    @Test
    fun `여러 스레드로 돌아도 종목 수와 행 수가 빠짐없이 세진다`() {
        val context = runner.start(job, LocalDate.of(2026, 11, 13))
        val symbols = (1..300).map { "S$it" }

        runner.isolatedAll(context, symbols, 3) { symbol ->
            if (symbol.endsWith("7")) error("fail $symbol")
            synchronized(context) { context.rowsWritten += 2 }
        }

        assertThat(context.symbolsFailed).isEqualTo(30)
        assertThat(context.symbolsOk).isEqualTo(270)
        assertThat(context.rowsWritten).isEqualTo(540)
    }

    private val session = LocalDate.of(2026, 11, 13)
    private fun running() = registry.get("option.job.running").gauge().value()

    @Test
    fun `먼저 제출한 워커가 지연돼도 나중에 끝난 실패를 먼저 회수한다`() {
        val context = runner.start(job, session)
        val release = CountDownLatch(1)
        val caller = thread {
            runner.isolatedAll(context, listOf("AAPL", "TSLA"), Executors.newFixedThreadPool(2)) { symbol ->
                if (symbol == "AAPL") release.await() else error("boom")
            }
        }
        val deadline = System.nanoTime() + 5_000_000_000
        while (context.failures.isEmpty() && System.nanoTime() < deadline) Thread.sleep(5)

        // AAPL이 아직 막혀 있는 동안 TSLA 실패가 이미 기록돼 있다
        assertThat(context.failures.map { it.unit }).containsExactly("TSLA")
        assertThat(context.symbolsOk).isZero()
        release.countDown()
        caller.join(5000)

        assertThat(context.symbolsOk).isEqualTo(1)
        assertThat(context.symbolsFailed).isEqualTo(1)
        assertThat(context.failures).hasSize(1)
    }

    @Test
    fun `복구한 단위는 성공으로 한 번만 세고 최종 실패는 실패 목록과 메트릭에 한 번씩만 남는다`() {
        val context = runner.start(job, session)

        runner.isolatedAll(context, listOf("A", "B", "C"), 2) { symbol ->
            when (symbol) {
                "A" -> context.noteRetry()
                "B" -> error("fail")
            }
        }

        assertThat(context.symbolsOk).isEqualTo(2)
        assertThat(context.symbolsRecovered).isEqualTo(1)
        assertThat(context.symbolsFailed).isEqualTo(1)
        assertThat(context.failures).hasSize(1)
        assertThat(registry.get("option.failure").tag("category", "OTHER").counter().count()).isEqualTo(1.0)
    }

    @Test
    fun `핵심 단위가 전부 실패하면 부가 작업이 성공해도 FAILED로 집계하고 실행 중 게이지는 정리된다`() {
        val context = runner.start(job, session)

        val result = runner.execute(context) {
            runner.auxiliary(it, "calendar") {}
            runner.isolatedAll(it, listOf("A", "B"), 2) { error("fail") }
        }

        assertThat(context.auxOk).isEqualTo(1)
        assertThat(context.symbolsOk).isZero()
        assertThat(context.symbolsFailed).isEqualTo(2)
        assertThat(result.status).isEqualTo(RunStatus.FAILED)
        assertThat(result.reason).isEqualTo(FailureCategory.OTHER)
        assertThat(registry.get("option.job").tag("result", "failed").timer().count()).isEqualTo(1)
        assertThat(registry.find("option.job").tag("result", "partial").timer()).isNull()
        assertThat(registry.find("option.job").tag("result", "success").timer()).isNull()
        assertThat(running()).isZero()
    }

    @Test
    fun `빈 응답 재요청으로 복구한 단위는 성공 한 번과 복구 한 번으로만 세고 PARTIAL이 아니다`() {
        val context = runner.start(job, session)
        val calls = AtomicInteger()

        val result = runner.execute(context) {
            runner.isolatedAll(it, listOf("A", "B"), 2) { symbol ->
                runner.retryIfEmpty(it, symbol, Duration.ZERO, { r: List<Int> -> r.isEmpty() }) {
                    if (symbol == "A" && calls.getAndIncrement() == 0) emptyList() else listOf(1)
                }
            }
        }

        assertThat(context.symbolsOk).isEqualTo(2)
        assertThat(context.symbolsRecovered).isEqualTo(1)
        assertThat(context.symbolsFailed).isZero()
        assertThat(context.failures).isEmpty()
        assertThat(registry.get("option.empty.recovered").tag("job", "sample").counter().count()).isEqualTo(1.0)
        assertThat(result.status).isEqualTo(RunStatus.SUCCESS)
        assertThat(running()).isZero()
    }

    @Test
    fun `워커가 스스로 취소돼도 그 종목만 실패로 집계하고 호출자 인터럽트 상태는 건드리지 않는다`() {
        val context = runner.start(job, session)

        val result = runner.execute(context) {
            runner.isolatedAll(it, listOf("A", "B"), 2) { symbol -> if (symbol == "A") throw CancellationException("worker") }
        }

        assertThat(context.symbolsFailed).isEqualTo(1)
        assertThat(context.symbolsOk).isEqualTo(1)
        assertThat(context.failures.map { it.unit }).containsExactly("A")
        assertThat(Thread.currentThread().isInterrupted).isFalse()
        assertThat(result.status).isEqualTo(RunStatus.PARTIAL)
        assertThat(running()).isZero()
    }

    private fun wrappedInterrupt() = ResourceAccessException("io", IOException("x", InterruptedException("stop")))

    @Test
    fun `감싼 인터럽트는 NETWORK가 아니라 CANCELLED이고 소켓 타임아웃은 취소가 아니다`() {
        assertThat(FailureCategory.of(wrappedInterrupt())).isEqualTo(FailureCategory.CANCELLED)
        assertThat(FailureCategory.of(ResourceAccessException("io", SocketTimeoutException("t")))).isEqualTo(FailureCategory.TIMEOUT)
    }

    @Test
    fun `isolated와 auxiliary와 execute는 감싼 인터럽트를 단위 실패로 삼키지 않고 FAILED CANCELLED로 끝내며 인터럽트를 복원한다`() {
        listOf<(RunContext) -> Unit>(
            { runner.isolated(it, "A") { throw wrappedInterrupt() } },
            { runner.auxiliary(it, "aux") { throw wrappedInterrupt() } },
        ).forEach { run ->
            val context = runner.start(job, session)
            val flag = AtomicBoolean(false)
            val result = AtomicReference<JobResult>()
            thread {
                result.set(runner.execute(context) { run(it) })
                flag.set(Thread.currentThread().isInterrupted)
            }.join(5000)

            assertThat(result.get().status).isEqualTo(RunStatus.FAILED)
            assertThat(result.get().reason).isEqualTo(FailureCategory.CANCELLED)
            assertThat(context.symbolsFailed).isZero()
            assertThat(context.auxFailed).isZero()
            assertThat(flag.get()).isTrue()
        }
        assertThat(running()).isZero()
    }

    @Test
    fun `중첩된 부가 작업 안의 재시도는 바깥 핵심 단위의 복구로 세지 않고 바깥 표시는 유지한다`() {
        val inner = runner.start(job, session)
        runner.isolated(inner, "A") { runner.auxiliary(inner, "repair") { inner.noteRetry() } }
        assertThat(inner.symbolsRecovered).isZero()

        val outer = runner.start(job, session)
        runner.isolated(outer, "A") { outer.noteRetry(); runner.auxiliary(outer, "repair") { outer.noteRetry(); error("x") } }
        assertThat(outer.symbolsRecovered).isEqualTo(1)
        assertThat(outer.auxFailed).isEqualTo(1)
    }

    @Test
    fun `제출이 거절된 단위도 실패로 집계되고 사라지지 않는다`() {
        val context = runner.start(job, session)
        val pool = Executors.newFixedThreadPool(1).also { it.shutdown() }

        runner.isolatedAll(context, listOf("A", "B"), pool) {}

        assertThat(context.symbolsFailed).isEqualTo(2)
        assertThat(context.symbolsOk).isZero()
        assertThat(context.failures.map { it.unit }).containsExactlyInAnyOrder("A", "B")
    }

    @Test
    fun `Error는 종목 실패로 삼키지 않고 올리며 실행 중 게이지와 결과 메트릭은 정리된다`() {
        val context = runner.start(job, session)

        assertThatThrownBy { runner.execute(context) { runner.isolatedAll(it, listOf("A"), 1) { throw OutOfMemoryError("oom") } } }
            .isInstanceOf(OutOfMemoryError::class.java)

        assertThat(context.symbolsFailed).isZero()
        assertThat(running()).isZero()
        assertThat(registry.get("option.job").tag("result", "failed").timer().count()).isEqualTo(1)
    }

    @Test
    fun `호출자 인터럽트는 워커를 멈추고 상태를 복원하며 FAILED CANCELLED로 끝난다`() {
        val context = runner.start(job, session)
        val started = CountDownLatch(1)
        val workerInterrupted = AtomicBoolean(false)
        val callerFlag = AtomicBoolean(false)
        val result = AtomicReference<JobResult>()
        val caller = thread {
            result.set(runner.execute(context) {
                runner.isolatedAll(it, listOf("A"), 1) {
                    started.countDown()
                    try { Thread.sleep(60_000) } catch (e: InterruptedException) { workerInterrupted.set(true); throw e }
                }
            })
            callerFlag.set(Thread.currentThread().isInterrupted)
        }
        started.await(5, TimeUnit.SECONDS)
        caller.interrupt()
        caller.join(5000)

        assertThat(caller.isAlive).isFalse()
        assertThat(workerInterrupted.get()).isTrue()
        assertThat(callerFlag.get()).isTrue()
        assertThat(result.get().status).isEqualTo(RunStatus.FAILED)
        assertThat(result.get().reason).isEqualTo(FailureCategory.CANCELLED)
        assertThat(running()).isZero()
    }

    @Test
    fun `재시도 시각이 마감과 같으면 해당 종목만 실패하고 다음 종목을 계속 처리한다`() {
        val instant = java.time.Instant.parse("2026-11-03T14:29:55Z")
        val fixed = JobRunner(mock(), diskGuard, SimpleMeterRegistry(), Clock.fixed(instant, java.time.ZoneOffset.UTC))
        val context = fixed.start(job, session).apply { deadline = instant.plusSeconds(5) }
        val calls = mutableListOf<String>()
        val result = fixed.execute(context) {
            fixed.isolatedAll(it, listOf("A", "B"), 1) { symbol ->
                fixed.retryIfEmpty(it, symbol, Duration.ofSeconds(5), { value: String -> value.isEmpty() }) {
                    calls += symbol
                    if (symbol == "A") "" else symbol
                }
            }
        }
        assertThat(calls).containsExactly("A", "B")
        assertThat(result.status).isEqualTo(RunStatus.PARTIAL)
        assertThat(context.failures.single().category).isEqualTo(FailureCategory.RETRY_WOULD_EXCEED_WINDOW)
        assertThat(context.failures.single().unit).isEqualTo("A")
        assertThat(context.symbolsOk).isEqualTo(1)
        assertThat(context.stoppedEarly).isFalse()
    }

    @Test
    fun `마감 뒤 대기열은 호출하지 않고 종료 사유와 건수를 한 번만 남긴다`() {
        val context = runner.start(job, session).apply { deadline = java.time.Instant.EPOCH }
        val result = runner.execute(context) {
            runner.isolatedAll(it, listOf("A", "B"), 1) { error("마감 후에는 호출할 수 없다") }
        }
        assertThat(result.reason).isEqualTo(FailureCategory.WINDOW_CLOSED)
        assertThat(context.failures.single().impact).isEqualTo(2)
        assertThat(context.symbolsFailed).isZero()
    }

    @Test
    fun `실제 마감 뒤 진행 중인 저장은 중단하지 않고 성공까지 집계한다`() {
        val started = CountDownLatch(2)
        val ended = AtomicInteger()
        val context = runner.start(job, session)

        val result = runner.execute(context) {
            runner.isolatedAll(it, listOf("A", "B", "C"), Executors.newFixedThreadPool(3)) { symbol ->
                if (symbol == "A") {
                    started.await(5, TimeUnit.SECONDS)
                    throw BusinessException(CollectionErrorCode.SNAPSHOT_WINDOW_CLOSED)
                }
                started.countDown()
                val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (!context.stoppedEarly && System.nanoTime() < limit) Thread.sleep(2)
                check(context.stoppedEarly)
                ended.incrementAndGet()
            }
        }

        assertThat(ended.get()).isEqualTo(2) // 돌아온 시점에 워커가 이미 끝나 있다
        assertThat(result.status).isEqualTo(RunStatus.FAILED)
        assertThat(result.reason).isEqualTo(FailureCategory.WINDOW_CLOSED)
        assertThat(context.symbolsFailed).isZero()
        assertThat(context.failures).hasSize(1)
        assertThat(context.symbolsOk).isEqualTo(2)
        assertThat(context.failures.single().impact).isEqualTo(1)
        assertThat(context.stoppedEarly).isTrue()
        assertThat(running()).isZero()
    }

    @Test
    fun `호출자가 인터럽트돼 CANCELLED로 끝나도 Slack 알림은 실제로 전송되고 인터럽트 상태는 복원된다`() {
        val bodies = java.util.concurrent.CopyOnWriteArrayList<String>()
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/hook") { ex ->
            bodies.add(String(ex.requestBody.readAllBytes()))
            ex.sendResponseHeaders(200, -1)
            ex.close()
        }
        server.start()
        try {
            val withSlack = JobRunner(
                mock(), diskGuard, SimpleMeterRegistry(), Clock.systemUTC(),
                SlackJobNotifier("http://127.0.0.1:${server.address.port}/hook"),
            )
            val started = CountDownLatch(1)
            val callerFlag = AtomicBoolean(false)
            val caller = thread {
                withSlack.execute(withSlack.start(job, session)) {
                    withSlack.isolatedAll(it, listOf("A"), 1) { started.countDown(); Thread.sleep(60_000) }
                }
                callerFlag.set(Thread.currentThread().isInterrupted)
            }
            started.await(5, TimeUnit.SECONDS)
            caller.interrupt()
            caller.join(5000)

            assertThat(bodies).hasSize(1)
            assertThat(bodies[0]).contains("[FAILED]", "CANCELLED")
            assertThat(callerFlag.get()).isTrue()
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `인터럽트가 반복돼도 워커가 실제로 끝난 뒤에 돌아오고 인터럽트 상태를 복원한다`() {
        val context = runner.start(job, session)
        val started = CountDownLatch(1)
        val workerDone = AtomicBoolean(false)
        val doneAtReturn = AtomicBoolean(false)
        val callerFlag = AtomicBoolean(false)
        val caller = thread {
            try {
                runner.isolatedAll(context, listOf("A"), 1) {
                    started.countDown()
                    // 인터럽트를 무시하고 한참 더 일한다
                    val end = System.nanoTime() + 500_000_000
                    while (System.nanoTime() < end) try { Thread.sleep(20) } catch (e: InterruptedException) {}
                    workerDone.set(true)
                }
            } catch (e: CancellationException) {
            }
            doneAtReturn.set(workerDone.get())
            callerFlag.set(Thread.currentThread().isInterrupted)
        }
        started.await(5, TimeUnit.SECONDS)
        repeat(5) { caller.interrupt(); Thread.sleep(30) }
        caller.join(10_000)

        assertThat(caller.isAlive).isFalse()
        assertThat(doneAtReturn.get()).isTrue()
        assertThat(callerFlag.get()).isTrue()
    }

    @Test
    fun `응답 본문과 URL과 키는 실패 메시지와 로그용 스택에 남지 않고 프레임은 남는다`() {
        val raw = "500 \"SECRETBODY\" https://x.test/p?api_key=KEY123"
        val cause = RestClientResponseException(raw, 500, "err", null, null, null)
        val stage = StageFailure("page2", 3, cause)
        val context = runner.start(job, session)

        runner.isolatedAll(context, listOf("A"), 1) { throw stage }

        val failure = context.failures.single()
        val trace = sanitizedTrace(stage)
        assertThat(stage.message + failure.message + trace.message).doesNotContain("SECRETBODY", "KEY123", "x.test")
        assertThat(failure.message).isEqualTo("HTTP 500")
        assertThat(trace.stackTrace).isNotEmpty()
        assertThat(sanitizeText("boom https://x.test/p?api_key=KEY123 token=abc")).doesNotContain("KEY123", "x.test", "abc")
        // 최하위 원인에 메시지가 없으면 상위 예외의 문맥 메시지를 살린다
        assertThat(safeMessage(IllegalStateException("outer https://x.test/p", NullPointerException())))
            .isEqualTo("outer <url>")
    }

    @Test
    fun `isolated가 예외로 끝나도 스레드 로컬 재시도 표시가 남지 않고 count는 누적 값을 돌려준다`() {
        val context = runner.start(job, session)

        runner.isolated(context, "A") {
            context.noteRetry()
            error("fail")
        }

        assertThat(context.retryState()).isNull()
        assertThat(context.count("occ_skipped")).isEqualTo(1L)
        assertThat(context.count("occ_skipped")).isEqualTo(2L)
    }

    @Test
    fun `실행 중 게이지는 Slack 알림이 끝날 때까지 유지된다`() {
        // 같은 레지스트리에 JobRunner를 또 만들면 게이지는 처음 러너의 카운터에 묶인 채라 0으로 읽힌다. 러너마다 레지스트리를 따로 쓴다
        val seen = java.util.concurrent.CopyOnWriteArrayList<Int>()
        val bodies = java.util.concurrent.CopyOnWriteArrayList<String>()
        val slackRegistry = SimpleMeterRegistry()
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/hook") { ex ->
            seen.add(slackRegistry.get("option.job.running").gauge().value().toInt())
            bodies.add(String(ex.requestBody.readAllBytes()))
            ex.sendResponseHeaders(200, -1)
            ex.close()
        }
        server.start()
        try {
            val notifier = SlackJobNotifier("http://127.0.0.1:${server.address.port}/hook")
            val withSlack = JobRunner(mock(), diskGuard, slackRegistry, Clock.systemUTC(), notifier)

            withSlack.execute(withSlack.start(job, session)) { error("boom") }
            withSlack.execute(withSlack.start(job, session)) { it.symbolsOk = 1; it.symbolsFailed = 1 }

            assertThat(seen).containsExactly(1, 1)
            assertThat(bodies[0]).contains("[FAILED]")
            assertThat(bodies[1]).contains("[PARTIAL]")
            assertThat(slackRegistry.get("option.job.running").gauge().value()).isZero()
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `일일 잡이 PARTIAL이나 FAILED면 Slack 알림을 한 번 보내고 알림이 터져도 결과는 그대로다`() {
        val notifier = mock<SlackJobNotifier>()
        whenever(notifier.notify(any(), any(), any())).thenThrow(RuntimeException("slack down"))
        val withSlack = JobRunner(mock(), diskGuard, registry, Clock.systemUTC(), notifier)

        val partial = withSlack.execute(withSlack.start(job, session)) { it.symbolsFailed = 1; it.symbolsOk = 1 }
        val failed = withSlack.execute(withSlack.start(job, session)) { error("boom") }

        assertThat(partial.status).isEqualTo(RunStatus.PARTIAL)
        assertThat(failed.status).isEqualTo(RunStatus.FAILED)
        verify(notifier, times(2)).notify(any(), any(), any())
    }

    @Test
    fun `백필 같은 background 잡은 Slack 알림을 보내지 않는다`() {
        val notifier = mock<SlackJobNotifier>()
        val withSlack = JobRunner(mock(), diskGuard, registry, Clock.systemUTC(), notifier)
        val backfill = object : Job {
            override val background = true
            override val diskRule = DiskRule.NONE
            override val name = "backfill"
            override fun run(context: RunContext) {}
        }

        withSlack.execute(withSlack.start(backfill, session)) { error("boom") }

        verify(notifier, never()).notify(any(), any(), any())
    }
}
