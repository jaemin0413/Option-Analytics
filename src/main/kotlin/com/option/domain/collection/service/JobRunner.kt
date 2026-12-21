package com.option.domain.collection.service

import com.option.domain.collection.job.Job
import com.option.domain.collection.vo.FailureCategory
import com.option.domain.collection.vo.RunStatus
import com.option.domain.collection.vo.causeChain
import com.option.global.apiPayLoad.error.CollectionErrorCode
import com.option.global.apiPayLoad.exception.BusinessException
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Duration
import java.time.LocalDate
import java.util.concurrent.Callable
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

// 마감은 잡 전체의 중단 사유지만, 대기할 시간이 부족한 것은 해당 종목의 실패다.
internal fun RunContext.checkWindow(clock: Clock, stage: String, wait: Duration = Duration.ZERO) {
    val end = deadline ?: return
    val now = clock.instant()
    val error = when {
        !now.isBefore(end) -> CollectionErrorCode.SNAPSHOT_WINDOW_CLOSED
        !now.plus(wait).isBefore(end) -> CollectionErrorCode.SNAPSHOT_RETRY_WOULD_EXCEED_WINDOW
        else -> return
    }
    throw BusinessException(error, mapOf("deadline" to end, "endpoint" to stage))
}

// 작업 돌리는 코드
@Service
class JobRunner(
    private val transactionTemplate: TransactionTemplate,
    private val diskGuard: DiskGuard,
    private val meterRegistry: MeterRegistry,
    private val clock: Clock,
    private val slackNotifier: SlackJobNotifier? = null,
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    companion object {
        private const val EMPTY_RETRIES = 3
        private const val TOP_FAILURES = 5
    }

    // 지금 도는 작업 수다. 배포 스크립트가 이 값이 0일 때만 앱을 재시작한다.
    private val running = meterRegistry.gauge("option.job.running", AtomicInteger(0))!!

    fun start(job: Job, session: LocalDate): RunContext = RunContext(job, session, clock.instant())

    // 작업 돌리고 판정한다. 요약 로그는 여기서만 한 줄 남긴다
    fun execute(context: RunContext, body: (RunContext) -> Unit = context.job::run): JobResult {
        var result = JobResult(context.runId, RunStatus.FAILED, FailureCategory.OTHER)
        var completed = false
        running.incrementAndGet()
        try {
            if (diskGuard.isTooLow(context.job)) {
                context.endReason = FailureCategory.DISK
                recordFailure(context, "DISK", FailureCategory.DISK, "디스크 여유 부족으로 시작하지 않음", core = false)
            } else {
                body(context)
            }
            completed = true
        } catch (e: Exception) {
            if (e.causeChain().any { it is InterruptedException }) Thread.currentThread().interrupt()
            val category = FailureCategory.of(e)
            context.endReason = category
            recordFailure(context, "JOB", category, safeMessage(e), core = false, cause = e)
            completed = true
        } finally {
            // 인터럽트 상태가 켜진 채면 Slack 전송이 즉시 실패한다. 끄고 마무리한 뒤 되돌린다
            val interrupted = Thread.interrupted()
            try {
                // Error는 잡지 않고 그대로 올리되 실패로 집계한다
                if (!completed && context.endReason == null) context.endReason = FailureCategory.OTHER
                result = judge(context)
                finish(context, result)
            } finally {
                // 요약·알림까지 끝난 뒤에 내린다. 배포 스크립트가 그 전에 재시작하지 않게
                running.decrementAndGet()
                if (interrupted) Thread.currentThread().interrupt()
            }
        }
        return result
    }

    // 핵심 단위 하나. 실패해도 다음 단위는 계속 받는다
    fun isolated(context: RunContext, unit: String, impact: Int = 1, body: () -> Unit) {
        context.startUnit()
        var ok = false
        try {
            body()
            ok = true
        } catch (e: Exception) {
            rethrowIfCancelled(e)
            unitFailed(context, unit, impact, e)
        } finally {
            val retried = context.unitRetried()
            if (ok) unitOk(context, retried)
        }
    }

    // 부가 작업 하나. 핵심 집계(symbolsOk/Failed)는 건드리지 않는다
    fun auxiliary(context: RunContext, unit: String, body: () -> Unit) {
        // 부가 작업 안의 재시도가 바깥 핵심 단위의 복구로 세어지지 않게 표시를 되돌린다
        val outerRetry = context.retryState()
        try {
            body()
            synchronized(context) { context.auxOk++ }
        } catch (e: Exception) {
            rethrowIfCancelled(e)
            synchronized(context) { context.auxFailed++ }
            fail(context, unit, core = false, impact = 1, e)
        } finally {
            context.restoreRetry(outerRetry)
        }
    }

    // 종목들을 n개의 스레드로 나눠서 돌린다
    fun isolatedAll(context: RunContext, symbols: List<String>, threads: Int, body: (String) -> Unit) =
        isolatedAll(context, symbols, Executors.newFixedThreadPool(threads), body)

    // 워커는 예외를 그대로 올리고, 호출자가 완료된 순서로 회수해 단위별로 한 번만 집계한다
    internal fun isolatedAll(context: RunContext, symbols: List<String>, pool: ExecutorService, body: (String) -> Unit) {
        // null은 대기열에서 마감된 종목이다. 이미 실행 중인 작업은 결과를 끝까지 회수한다.
        val completion = ExecutorCompletionService<Boolean?>(pool)
        val units = HashMap<Future<Boolean?>, String>()
        var skipped = 0
        var interrupted: InterruptedException? = null
        try {
            for (symbol in symbols) {
                try {
                    units[completion.submit(Callable<Boolean?> {
                        if (context.stoppedEarly || context.deadline?.let { !clock.instant().isBefore(it) } == true) {
                            return@Callable null
                        }
                        context.startUnit()
                        try {
                            body(symbol)
                            context.unitRetried()
                        } finally {
                            context.startUnit()
                        }
                    })] = symbol
                } catch (e: RejectedExecutionException) {
                    unitFailed(context, symbol, 1, e)
                }
            }
            repeat(units.size) {
                val future = completion.take()
                val symbol = units.getValue(future)
                try {
                    val retried = future.get()
                    if (retried == null) {
                        context.stoppedEarly = true
                        skipped++
                    } else {
                        unitOk(context, retried)
                    }
                } catch (e: ExecutionException) {
                    val cause = e.cause ?: e
                    if (cause !is Exception) throw cause
                    if (FailureCategory.of(cause) == FailureCategory.WINDOW_CLOSED) {
                        context.stoppedEarly = true
                        skipped++
                    } else {
                        unitFailed(context, symbol, 1, cause)
                    }
                } catch (e: CancellationException) {
                    unitFailed(context, symbol, 1, e)
                }
            }
            if (skipped > 0) {
                context.endReason = FailureCategory.WINDOW_CLOSED
                recordFailure(
                    context, "JOB", FailureCategory.WINDOW_CLOSED, "스냅샷 복구 시간 종료로 중단",
                    core = false, impact = skipped,
                )
            }
        } catch (e: InterruptedException) {
            interrupted = e
        } finally {
            // 남은 워커를 멈추고, 워커가 DB를 더 바꾸지 않을 때까지 기다린 뒤에 돌아간다
            pool.shutdownNow()
            awaitWorkers(context, pool)
        }
        interrupted?.let {
            Thread.currentThread().interrupt()
            throw CancellationException("호출자 인터럽트로 수집 중단").apply { initCause(it) }
        }
    }

    // 종목 응답이 0건이면 그 종목만 다시 받고, 끝까지 0건이면 계약이 없는 종목으로 본다.
    fun <T> retryIfEmpty(
        context: RunContext,
        symbol: String,
        wait: Duration,
        isEmpty: (T) -> Boolean,
        fetch: () -> T,
    ): T {
        var result = fetch()
        if (!isEmpty(result)) return result

        for (attempt in 1..EMPTY_RETRIES) {
            context.checkWindow(clock, symbol, wait)
            Thread.sleep(wait.toMillis())
            context.checkWindow(clock, symbol)
            result = fetch()
            if (!isEmpty(result)) {
                context.noteRetry()
                meterRegistry.counter("option.empty.recovered", "job", context.job.name).increment()
                logger.warn(
                    "runId={} job={} session={} symbol={} 0건 응답이 {}번째 재요청에서 복구됨",
                    context.runId, context.job.name, context.session, symbol, attempt,
                )
                return result
            }
        }

        logger.info(
            "runId={} job={} session={} symbol={} 재요청 {}회 뒤에도 0건, 계약 없는 종목으로 봄",
            context.runId, context.job.name, context.session, symbol, EMPTY_RETRIES,
        )
        return result
    }

    // 적재 측정용
    fun <T> inTransaction(context: RunContext, body: () -> T): T {
        val started = clock.millis()
        try {
            return transactionTemplate.execute { body() } as T
        } finally {
            meterRegistry.timer("option.db.load", "job", context.job.name)
                .record(Duration.ofMillis(clock.millis() - started))
        }
    }

    // 최종 실패 한 건을 기록한다. 메트릭은 최종 실패에만 한 번 올린다
    fun recordFailure(
        context: RunContext,
        symbol: String,
        category: FailureCategory,
        message: String?,
        core: Boolean = true,
        stage: String? = null,
        attempts: Int = 1,
        impact: Int = 1,
        cause: Throwable? = null,
    ) {
        val text = sanitize(message)
        context.addFailure(UnitFailure(symbol, core, stage, category, attempts, impact, text))
        meterRegistry.counter("option.failure", "job", context.job.name, "category", category.name).increment()
        // 예상 밖 오류만 스택을 남긴다
        // 원본 예외 메시지에는 응답 본문·URL이 있을 수 있어 sanitize한 복사본의 프레임만 남긴다
        val stack = cause?.takeIf { category == FailureCategory.OTHER || symbol == "JOB" }?.let(::sanitizedTrace)
        logger.warn(
            "runId={} job={} session={} unit={} core={} stage={} category={} attempts={} impact={} 최종 실패: {}",
            context.runId, context.job.name, context.session, symbol, core, stage, category, attempts, impact, text, stack,
        )
    }

    private fun unitOk(context: RunContext, retried: Boolean) = synchronized(context) {
        context.symbolsOk++
        if (retried) context.symbolsRecovered++
    }

    private fun unitFailed(context: RunContext, unit: String, impact: Int, e: Exception) {
        synchronized(context) { context.symbolsFailed++ }
        fail(context, unit, core = true, impact = impact, e)
    }

    private fun fail(context: RunContext, unit: String, core: Boolean, impact: Int, e: Exception) {
        val stageFailure = e as? StageFailure
        recordFailure(
            context, unit, FailureCategory.of(e), safeMessage(e),
            core = core, stage = stageFailure?.stage, attempts = stageFailure?.attempts ?: 1, impact = impact, cause = e,
        )
    }

    // 단위 실패로 삼키면 잡 취소가 사라지므로 그대로 올린다
    private fun rethrowIfCancelled(e: Exception) {
        if (FailureCategory.of(e) != FailureCategory.CANCELLED) return
        if (e.causeChain().any { it is InterruptedException }) Thread.currentThread().interrupt()
        throw e
    }

    private fun awaitWorkers(context: RunContext, pool: ExecutorService) {
        // 워커가 실제로 끝날 때까지 기다린다. 인터럽트는 삼켰다가 정리 뒤에 한 번 복원한다
        var interrupted = false
        while (true) {
            try {
                if (pool.awaitTermination(1, TimeUnit.MINUTES)) break
                logger.warn("runId={} job={} 워커 종료 대기 중", context.runId, context.job.name)
            } catch (e: InterruptedException) {
                interrupted = true
                pool.shutdownNow()
            }
        }
        if (interrupted) Thread.currentThread().interrupt()
    }

    private fun judge(context: RunContext): JobResult {
        val status = when {
            context.endReason != null -> RunStatus.FAILED
            context.symbolsFailed > 0 && context.symbolsOk == 0 -> RunStatus.FAILED
            context.symbolsFailed > 0 || context.auxFailed > 0 -> RunStatus.PARTIAL
            else -> RunStatus.SUCCESS
        }
        val failures = context.failures
        val reason = if (status == RunStatus.SUCCESS) null
        else context.endReason ?: (failures.firstOrNull { it.core } ?: failures.firstOrNull())?.category
        return JobResult(context.runId, status, reason)
    }

    private fun finish(context: RunContext, result: JobResult) {
        val duration = Duration.between(context.startedAt, clock.instant())
        // 실패해서 빨리 끝난 실행이 빨라진 것처럼 보이지 않게 결과로 나눈다
        meterRegistry.timer("option.job", "job", context.job.name, "result", result.status.name.lowercase()).record(duration)
        // 적재 시간(option.db.load)과 나눠 rows/s를 본다
        meterRegistry.counter("option.rows", "job", context.job.name).increment(context.rowsWritten.toDouble())

        val failures = context.failures
        val top = failures.sortedByDescending { it.impact }.take(TOP_FAILURES)
            .joinToString(", ") { "${it.unit}/${it.stage ?: "-"}/${it.category}/${it.attempts}/${it.impact}" }
        val format = "run summary runId={} job={} session={} trigger={} status={} reason={} " +
            "core ok={} recovered={} failed={} aux ok={} failed={} rows={} durationMs={} counts={} deadline={} " +
            "stoppedEarly={} notes={} failures={} top=[{}] 전체 목록은 runId로 로그 검색"
        val args = arrayOf<Any?>(
            context.runId, context.job.name, context.session, context.trigger, result.status, result.reason,
            context.symbolsOk, context.symbolsRecovered, context.symbolsFailed, context.auxOk, context.auxFailed,
            context.rowsWritten, duration.toMillis(), context.counts(), context.deadline,
            context.stoppedEarly, context.notes(), failures.size, top,
        )
        when (result.status) {
            RunStatus.SUCCESS -> logger.info(format, *args)
            RunStatus.PARTIAL -> logger.warn(format, *args)
            RunStatus.FAILED -> logger.error(format, *args)
        }
        // 백필 등 background 잡은 알리지 않는다. 알림 실패는 잡 결과에 영향 없다
        if (!context.job.background) {
            try {
                slackNotifier?.notify(context, result, duration)
            } catch (e: Exception) {
                logger.warn("runId={} Slack 알림 예외 {}", context.runId, e.javaClass.simpleName)
            }
        }
    }

    private fun sanitize(message: String?): String? = sanitizeText(message)
}
