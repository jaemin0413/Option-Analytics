package com.option.domain.collection.service

import com.fasterxml.jackson.core.JsonProcessingException
import com.option.domain.collection.vo.FailureCategory
import com.option.domain.collection.job.Job
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.LoggerFactory
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.client.HttpClientErrorException
import org.springframework.web.client.HttpServerErrorException
import org.springframework.web.client.RestClientException
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.http.HttpTimeoutException
import java.time.Clock
import java.time.Duration
import java.time.LocalDate
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

// 작업 돌리는 코드
@Service
class JobRunner(
    private val transactionTemplate: TransactionTemplate,
    private val diskGuard: DiskGuard,
    private val meterRegistry: MeterRegistry,
    private val clock: Clock,
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    companion object {
        private const val EMPTY_RETRIES = 3
    }

    // 지금 도는 작업 수다. 배포 스크립트가 이 값이 0일 때만 앱을 재시작한다.
    private val running = meterRegistry.gauge("option.job.running", AtomicInteger(0))!!

    fun start(job: Job, session: LocalDate): RunContext = RunContext(job, session, clock.instant())

    // 작업 돌리고 로깅
    fun execute(context: RunContext, body: (RunContext) -> Unit = context.job::run) {
        // 실패해서 빨리 끝난 실행이 빨라진 것처럼 보이지 않게 결과로 나눈다
        var result = "failed"
        running.incrementAndGet()
        try {
            if (diskGuard.isTooLow(context.job)) {
                recordFailure(context, "DISK", FailureCategory.DISK, "디스크 여유 부족으로 시작하지 않음")
                return
            }
            body(context)
            result = if (context.symbolsFailed > 0) "partial" else "success"
        } catch (e: Exception) {
            recordFailure(context, "JOB", classify(e), e.message)
            logger.error("job={} session={} 실패", context.job.name, context.session, e)
        } finally {
            running.decrementAndGet()
            meterRegistry.timer("option.job", "job", context.job.name, "result", result)
                .record(Duration.between(context.startedAt, clock.instant()))
            // 적재 시간(option.db.load)과 나눠 rows/s를 본다
            meterRegistry.counter("option.rows", "job", context.job.name).increment(context.rowsWritten.toDouble())
            logger.info(
                "job={} session={} ok={} failed={} rows={} stoppedEarly={} {}",
                context.job.name, context.session, context.symbolsOk, context.symbolsFailed,
                context.rowsWritten, context.stoppedEarly, context.notes(),
            )
        }
    }

    // 종목 하나 못 받아도 다른 종목은 받아오게끔
    fun isolated(context: RunContext, symbol: String, body: () -> Unit) {
        try {
            body()
            synchronized(context) { context.symbolsOk++ }
        } catch (e: Exception) {
            synchronized(context) { context.symbolsFailed++ }
            recordFailure(context, symbol, classify(e), e.message)
        }
    }

    // 종목들을 n개의 스레드로 나눠서 될린다
    fun isolatedAll(context: RunContext, symbols: List<String>, threads: Int, body: (String) -> Unit) {
        val pool = Executors.newFixedThreadPool(threads)
        try {
            symbols.map { symbol -> pool.submit { isolated(context, symbol) { body(symbol) } } }.forEach { it.get() }
        } finally {
            pool.shutdown()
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
            Thread.sleep(wait.toMillis())
            result = fetch()
            if (!isEmpty(result)) {
                meterRegistry.counter("option.empty.recovered", "job", context.job.name).increment()
                logger.warn(
                    "job={} session={} symbol={} 0건 응답이 {}번째 재요청에서 복구됨",
                    context.job.name, context.session, symbol, attempt,
                )
                return result
            }
        }

        logger.info(
            "job={} session={} symbol={} 재요청 {}회 뒤에도 0건, 계약 없는 종목으로 봄",
            context.job.name, context.session, symbol, EMPTY_RETRIES,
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

    // 실패 로깅용
    fun recordFailure(context: RunContext, symbol: String, category: FailureCategory, message: String?) {
        meterRegistry.counter("option.failure", "job", context.job.name, "category", category.name).increment()
        logger.warn("job={} session={} symbol={} category={} {}", context.job.name, context.session, symbol, category, sanitize(message))
    }

    // 예외 나누기
    private fun classify(e: Exception): FailureCategory {
        val causes = generateSequence<Throwable>(e) { it.cause }
        return when {
            causes.any { it is HttpTimeoutException || it is SocketTimeoutException } -> FailureCategory.TIMEOUT
            e is RestClientException && causes.any { it is IOException } -> FailureCategory.NETWORK
            e is HttpClientErrorException.TooManyRequests -> FailureCategory.RATE_LIMIT
            e is HttpServerErrorException -> FailureCategory.SERVER_ERROR
            e is HttpClientErrorException -> FailureCategory.CLIENT_ERROR
            e is JsonProcessingException -> FailureCategory.PARSE
            e is DataIntegrityViolationException -> FailureCategory.DB_CONSTRAINT
            else -> FailureCategory.OTHER
        }
    }

    private fun sanitize(message: String?): String? = message?.replace(Regex("api_key=[^&\\s\"]+"), "api_key=***")
}
