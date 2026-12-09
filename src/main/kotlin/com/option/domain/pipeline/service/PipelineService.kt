package com.option.domain.pipeline.service

import com.option.domain.collection.service.JobRunner
import com.option.domain.journal.service.JournalService
import com.option.domain.market.service.TradingCalendarService
import com.option.domain.market.util.MarketTime
import com.option.domain.model.service.HitRateService
import com.option.domain.model.service.PublishService
import com.option.domain.collection.job.Job
import com.option.domain.pipeline.job.SnapshotJob
import com.option.domain.pipeline.job.StockJob
import com.option.global.apiPayLoad.error.CollectionErrorCode
import com.option.global.apiPayLoad.exception.BusinessException
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.core.task.TaskExecutor
import org.springframework.stereotype.Service
import java.time.Clock
import java.time.LocalDate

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
    // 예약실행
    fun runNow(job: Job, session: LocalDate) {
        jobRunner.execute(jobRunner.start(job, session))
    }

    // 수동실행
    fun runManual(job: Job, requested: LocalDate?) {
        val session = requested ?: defaultSession(job)
        if (!job.background && !tradingCalendarService.calendar().isSession(session)) {
            throw BusinessException(CollectionErrorCode.NOT_TRADING_SESSION, mapOf("session" to session))
        }
        if (job is SnapshotJob) validateSnapshotWindow(session)
        val context = jobRunner.start(job, session)
        val executor = if (job.background) backgroundExecutor else manualExecutor
        executor.execute {
            jobRunner.execute(context) {
                if (job is SnapshotJob) validateSnapshotWindow(session)
                job.run(it)
            }
        }
    }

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
    fun publish(session: LocalDate) {
        publishService.publish(session)
        journalService.attachPublication(session)
        // 늦게 공개된 날이 이미 계산된 과거 성적에서 빠지지 않게 한다
        hitRateService.clearCache()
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
