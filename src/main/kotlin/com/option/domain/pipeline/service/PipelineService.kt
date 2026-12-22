package com.option.domain.pipeline.service

import com.option.domain.collection.service.JobResult
import com.option.domain.collection.service.JobRunner
import com.option.domain.collection.service.RunContext
import com.option.domain.collection.vo.RunStatus
import com.option.domain.collection.vo.Trigger
import com.option.domain.journal.service.JournalService
import com.option.domain.market.service.TradingCalendarService
import com.option.domain.market.util.MarketTime
import com.option.domain.model.service.HitRateService
import com.option.domain.model.service.PublishService
import com.option.domain.model.vo.HitRateMode
import com.option.domain.collection.job.Job
import com.option.domain.pipeline.job.SnapshotJob
import com.option.domain.pipeline.job.StockJob
import com.option.global.apiPayLoad.error.CollectionErrorCode
import com.option.global.apiPayLoad.exception.BusinessException
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.core.task.TaskExecutor
import org.springframework.stereotype.Service
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException

// 작업을 어느 스레드에서 돌릴지 결정하는 코드
@Service
class PipelineService(
    private val jobRunner: JobRunner,
    private val publishService: PublishService,
    private val journalService: JournalService,
    private val hitRateService: HitRateService,
    private val tradingCalendarService: TradingCalendarService,
    @Qualifier("backgroundExecutor") private val backgroundExecutor: TaskExecutor,
    @Qualifier("manualExecutor") private val manualExecutor: TaskExecutor,
    private val clock: Clock,
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    // shortcut: 점유와 최근 결과는 메모리에만 있어 재시작하면 사라지고 다른 인스턴스는 못 막는다, 다중 인스턴스가 되면 영속화한다
    // 수동 접수가 거절되면 예약 실행은 점유 해제 뒤에 판단한다. 실제 잡 실행은 잠그지 않는다.
    private val admissionLock = Any()
    private val claims = ConcurrentHashMap<Pair<String, LocalDate>, UUID>()
    private val lastStatus = ConcurrentHashMap<Pair<String, LocalDate>, RunStatus>()
    private val publishLocks = ConcurrentHashMap<LocalDate, PublishLock>()

    companion object {
        // 발표 전에 결과를 확인하는 일일 잡
        private val PUBLISH_INPUTS = listOf("snapshot", "contract", "stock", "publish")
    }

    // 예약실행
    // 창 검사는 runner.execute 안(execute())에서만 한다. 닫혀 있어도 FAILED 기록·지표·Slack이 남게
    fun runNow(job: Job, session: LocalDate): JobResult {
        val context = jobRunner.start(job, session)
        context.trigger = Trigger.SCHEDULED
        synchronized(admissionLock) { claim(context) }
        return runClaimed(context) { jobRunner.execute(context) { execute(job, session, it) } }
    }

    // 예약·수동이 같은 실행 창 검사를 실제 실행 직전에 한 번 더 한다
    private fun execute(job: Job, session: LocalDate, context: RunContext) {
        if (job is SnapshotJob) {
            validateSnapshotWindow(session)
            context.deadline = snapshotDeadline(session)
        }
        job.run(context)
    }

    // 수동실행. 실행기에 넘긴 뒤 바로 돌아오고, 결과는 runId로 로그에서 찾는다.
    fun runManual(job: Job, requested: LocalDate?): RunContext {
        val session = requested ?: defaultSession(job)
        if (!job.background && !tradingCalendarService.calendar().isSession(session)) {
            throw BusinessException(CollectionErrorCode.NOT_TRADING_SESSION, mapOf("session" to session))
        }
        if (job is SnapshotJob) validateSnapshotWindow(session)
        val context = jobRunner.start(job, session)
        context.trigger = Trigger.MANUAL
        synchronized(admissionLock) {
            claim(context)
            val executor = if (job.background) backgroundExecutor else manualExecutor
            try {
                executor.execute {
                    runClaimed(context) { jobRunner.execute(context) { execute(job, session, it) } }
                }
            } catch (e: RejectedExecutionException) {
                claims.remove(context.job.name to session, context.runId)
                throw BusinessException(CollectionErrorCode.JOB_REJECTED, mapOf("job" to job.name, "session" to session))
            } catch (e: Throwable) {
                // 제출 자체가 다른 이유로(Error 포함) 실패해도 점유를 남기지 않고 그대로 올린다
                claims.remove(context.job.name to session, context.runId)
                throw e
            }
        }
        logger.info("job={} session={} runId={} trigger={} 접수", job.name, session, context.runId, context.trigger)
        return context
    }

    // 같은 잡·거래일은 대기 중인 것까지 포함해 한 번에 하나만 돈다
    private fun claim(context: RunContext) {
        val existing = claims.putIfAbsent(context.job.name to context.session, context.runId) ?: return
        throw BusinessException(
            CollectionErrorCode.JOB_ALREADY_RUNNING,
            mapOf("runId" to existing, "job" to context.job.name, "session" to context.session),
        )
    }

    // 실제로 끝난 뒤에만 점유를 푼다. Error로 끝나도 푼다.
    private fun runClaimed(context: RunContext, body: () -> JobResult): JobResult {
        val key = context.job.name to context.session
        var status = RunStatus.FAILED
        try {
            return body().also { status = it.status }
        } finally {
            lastStatus[key] = status
            claims.remove(key, context.runId)
        }
    }

    // 스냅샷은 다음 정규장이 열리기 전까지만 받는다
    private fun snapshotDeadline(session: LocalDate): Instant? =
        tradingCalendarService.calendar().next(session)?.let(tradingCalendarService::openAt)

    private fun validateSnapshotWindow(session: LocalDate) {
        val now = clock.instant()
        val today = now.atZone(MarketTime.ET).toLocalDate()
        val closeAt = tradingCalendarService.closeAt(today)
        val openAt = tradingCalendarService.openAt(today)
        val allowedSession = when {
            closeAt != null && !now.isBefore(closeAt) -> today
            openAt == null || now.isBefore(openAt) -> tradingCalendarService.calendar().prev(today)
            else -> null
        }
        if (session != allowedSession) {
            throw BusinessException(
                CollectionErrorCode.SNAPSHOT_WINDOW_CLOSED,
                mapOf("session" to session, "allowedSession" to allowedSession),
            )
        }
    }

    // 발표를 확정하고 발표 전에 저장된 판단 기록에 그 발표를 붙인다
    // shortcut: 같은 프로세스 안에서만 거래일별로 직렬화한다, 다중 인스턴스가 되면 DB 잠금이나 상태 조건부 갱신으로 바꾼다
    fun publish(session: LocalDate) {
        // 쓰는 쪽이 없으면 잠금을 지워 거래일마다 쌓이지 않게 한다. 다른 거래일끼리는 서로 막지 않는다
        val lock = publishLocks.compute(session) { _, held -> (held ?: PublishLock()).also { it.users++ } }!!
        try {
            synchronized(lock) {
                warnUnconfirmedInputs(session)
                publishService.publish(session)
                // 늦게 공개된 날이 이미 계산된 과거 성적에서 빠지지 않게 한다. 판단 기록이 실패해도 비운다
                hitRateService.clearCache(HitRateMode.LIVE)
                journalService.attachPublication(session)
            }
        } finally {
            publishLocks.compute(session) { _, held -> if (--held!!.users == 0) null else held }
        }
    }

    private class PublishLock { var users = 0 }

    // 수집이 실패했거나 아직 돌거나 재시작으로 결과를 모르면 경고만 남기고 발표는 막지 않는다
    private fun warnUnconfirmedInputs(session: LocalDate) {
        for (name in PUBLISH_INPUTS) {
            val key = name to session
            val state = if (claims.containsKey(key)) "RUNNING" else lastStatus[key]?.name ?: "UNKNOWN"
            if (state != RunStatus.SUCCESS.name) {
                logger.warn("발표 전 수집 상태 확인 필요 job={} session={} state={}", name, session, state)
            }
        }
    }

    private fun defaultSession(job: Job): LocalDate {
        val today = clock.instant().atZone(MarketTime.ET).toLocalDate()
        if (job.background) return today
        val closeAt = tradingCalendarService.closeAt(today)
        val closed = if (closeAt == null) false else clock.instant().isAfter(closeAt)
        if (closed && (job is StockJob || job is SnapshotJob)) return today
        return tradingCalendarService.calendar().prev(today) ?: today
    }
}
