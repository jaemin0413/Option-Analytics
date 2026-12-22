package com.option.domain.pipeline.service

import com.option.domain.collection.service.JobResult
import com.option.domain.collection.service.JobRunner
import com.option.domain.collection.service.RunContext
import com.option.domain.collection.service.SnapshotCollector
import com.option.global.config.AsyncConfig
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import com.option.domain.collection.vo.FailureCategory
import com.option.domain.collection.vo.RunStatus
import com.option.domain.journal.service.JournalService
import com.option.domain.market.service.TradingCalendarService
import com.option.domain.model.service.HitRateService
import com.option.domain.model.vo.HitRateMode
import com.option.domain.model.service.PublishService
import org.junit.jupiter.api.Test
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.times
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import com.option.domain.market.util.SessionCalendar
import com.option.domain.pipeline.job.SnapshotJob
import com.option.global.apiPayLoad.error.CollectionErrorCode
import com.option.global.apiPayLoad.exception.BusinessException
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.verifyNoMoreInteractions
import org.mockito.kotlin.whenever
import org.springframework.core.task.TaskExecutor
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

class PipelineServiceTest {
    @ParameterizedTest
    @CsvSource(
        "2026-11-02T14:29:59Z, 2026-10-30, true",
        "2026-11-02T14:30:00Z, 2026-10-30, false",
        "2026-11-02T20:59:59Z, 2026-11-02, false",
        "2026-11-02T21:00:00Z, 2026-11-02, true",
        "2026-11-02T21:00:00Z, 2026-10-30, false",
    )
    fun `수동 스냅샷은 세션 마감부터 다음 개장 전까지만 실행한다`(
        time: String,
        requested: LocalDate,
        allowed: Boolean,
    ) {
        val now = Instant.parse(time)
        val today = LocalDate.of(2026, 11, 2)
        val calendar = mock<TradingCalendarService>()
        whenever(calendar.calendar()).thenReturn(SessionCalendar(listOf(today.minusDays(3), today)))
        whenever(calendar.openAt(today)).thenReturn(Instant.parse("2026-11-02T14:30:00Z"))
        whenever(calendar.closeAt(today)).thenReturn(Instant.parse("2026-11-02T21:00:00Z"))
        val snapshot = SnapshotJob(mock())
        val runner = mock<JobRunner>()
        whenever(runner.start(snapshot, requested)).thenReturn(RunContext(snapshot, requested, now))
        val executor = mock<TaskExecutor>()
        val pipeline = PipelineService(runner, mock(), mock(), mock(), calendar, mock(), executor, Clock.fixed(now, ZoneOffset.UTC))

        if (allowed) {
            pipeline.runManual(snapshot, requested)
            verify(executor).execute(any())
        } else {
            val exception = assertThrows<BusinessException> { pipeline.runManual(snapshot, requested) }
            assertThat(exception.errorCode).isEqualTo(CollectionErrorCode.SNAPSHOT_WINDOW_CLOSED)
            verifyNoInteractions(executor)
        }
    }

    private val today = LocalDate.of(2026, 11, 2)
    private val afterClose = Instant.parse("2026-11-02T21:00:00Z")

    private fun calendar(): TradingCalendarService {
        val calendar = mock<TradingCalendarService>()
        whenever(calendar.calendar()).thenReturn(SessionCalendar(listOf(today.minusDays(3), today)))
        whenever(calendar.openAt(today)).thenReturn(Instant.parse("2026-11-02T14:30:00Z"))
        whenever(calendar.closeAt(today)).thenReturn(afterClose)
        return calendar
    }

    @Test
    fun `예약 실행의 마감 조회 실패도 잡 실패로 기록하고 점유를 해제한다`() {
        val clock = Clock.fixed(afterClose, ZoneOffset.UTC)
        val registry = SimpleMeterRegistry()
        val runner = JobRunner(mock(), mock(), registry, clock)
        val requests = mock<SnapshotCollector>()
        val snapshot = SnapshotJob(requests)
        val calendar = calendar()
        val next = today.plusDays(1)
        whenever(calendar.calendar()).thenReturn(SessionCalendar(listOf(today, next)))
        whenever(calendar.openAt(next)).thenThrow(IllegalStateException("calendar offline"))
            .thenReturn(Instant.parse("2026-11-03T14:30:00Z"))
        val pipeline = PipelineService(runner, mock(), mock(), mock(), calendar, mock(), mock(), clock)

        val failed = pipeline.runNow(snapshot, today)

        assertThat(failed.status).isEqualTo(RunStatus.FAILED)
        assertThat(registry.get("option.job").tag("result", "failed").timer().count()).isEqualTo(1)
        verifyNoInteractions(requests)
        assertThat(pipeline.runNow(snapshot, today).status).isEqualTo(RunStatus.SUCCESS)
        verify(requests).collect(any())
    }

    @Test
    fun `실제 수동 실행기가 포화되면 스냅샷을 대기시키지 않고 예약 실행은 허용한다`() {
        val clock = Clock.fixed(afterClose, ZoneOffset.UTC)
        val requests = mock<SnapshotCollector>()
        val snapshot = SnapshotJob(requests)
        val executor = AsyncConfig().manualExecutor().apply { initialize() }
        val runner = JobRunner(mock(), mock(), SimpleMeterRegistry(), clock)
        val calendar = calendar()
        val next = today.plusDays(1)
        whenever(calendar.calendar()).thenReturn(SessionCalendar(listOf(today, next)))
        whenever(calendar.openAt(next)).thenReturn(Instant.parse("2026-11-03T14:30:00Z"))
        val pipeline = PipelineService(runner, mock(), mock(), mock(), calendar, mock(), executor, clock)
        val started = CountDownLatch(2)
        val release = CountDownLatch(1)
        try {
            repeat(2) {
                executor.execute {
                    started.countDown()
                    release.await(10, TimeUnit.SECONDS)
                }
            }
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue()
            val rejected = assertThrows<BusinessException> { pipeline.runManual(snapshot, today) }
            assertThat(rejected.errorCode).isEqualTo(CollectionErrorCode.JOB_REJECTED)
            assertThat(pipeline.runNow(snapshot, today).status).isEqualTo(RunStatus.SUCCESS)
            verify(requests).collect(any())
        } finally {
            release.countDown()
            executor.shutdown()
        }
    }

    @Test
    fun `수동 스냅샷의 마감은 접수 시각이 아닌 실제 실행 시점의 달력에서 읽는다`() {
        val clock = Clock.fixed(afterClose, ZoneOffset.UTC)
        val requests = mock<SnapshotCollector>()
        val snapshot = SnapshotJob(requests)
        val runner = JobRunner(mock(), mock(), SimpleMeterRegistry(), clock)
        val calendar = calendar()
        val next = today.plusDays(1)
        whenever(calendar.calendar()).thenReturn(SessionCalendar(listOf(today, next)))
        val pending = mutableListOf<Runnable>()
        val executor = TaskExecutor { pending += it }
        val pipeline = PipelineService(runner, mock(), mock(), mock(), calendar, mock(), executor, clock)

        val context = pipeline.runManual(snapshot, today)
        val deadline = Instant.parse("2026-11-03T14:30:00Z")
        whenever(calendar.openAt(next)).thenReturn(deadline)
        pending.single().run()

        assertThat(context.deadline).isEqualTo(deadline)
        verify(requests).collect(context)
    }

    @Test
    fun `제출이 Error로 실패해도 점유를 풀고 그대로 올린다`() {
        val snapshot = SnapshotJob(mock())
        val runner = mock<JobRunner>()
        whenever(runner.start(snapshot, today)).thenAnswer { RunContext(snapshot, today, afterClose) }
        val executor = mock<TaskExecutor>()
        doThrow(StackOverflowError()).doNothing().whenever(executor).execute(any())
        val pipeline = PipelineService(runner, mock(), mock(), mock(), calendar(), mock(), executor, Clock.fixed(afterClose, ZoneOffset.UTC))

        assertThrows<StackOverflowError> { pipeline.runManual(snapshot, today) }

        // 점유가 남았다면 JOB_ALREADY_RUNNING이 난다
        pipeline.runManual(snapshot, today)
        verify(executor, times(2)).execute(any())
    }

    @Test
    fun `예약 스냅샷은 처음부터 창 밖이어도 runner 안에서 WINDOW_CLOSED로 실패하고 수집기는 건드리지 않는다`() {
        val requests = mock<com.option.domain.collection.service.SnapshotCollector>()
        val snapshot = SnapshotJob(requests)
        val before = Instant.parse("2026-11-02T14:30:00Z") // 개장 시각, 세션 today는 아직 허용 안 됨
        val runner = mock<JobRunner>()
        whenever(runner.start(snapshot, today)).thenAnswer { RunContext(snapshot, today, before) }
        var bodyInvoked = false
        // 실제 JobRunner처럼 본문 예외를 실패 결과로 바꿔 기록·알림 경로로 돌려준다
        whenever(runner.execute(any(), any())).thenAnswer {
            bodyInvoked = true
            @Suppress("UNCHECKED_CAST")
            val body = it.getArgument<(RunContext) -> Unit>(1)
            try {
                body(it.getArgument(0))
                JobResult(UUID.randomUUID(), RunStatus.SUCCESS, null)
            } catch (e: Exception) {
                JobResult(UUID.randomUUID(), RunStatus.FAILED, FailureCategory.of(e))
            }
        }
        val pipeline = PipelineService(runner, mock(), mock(), mock(), calendar(), mock(), mock(), Clock.fixed(before, ZoneOffset.UTC))

        val result = pipeline.runNow(snapshot, today)

        assertThat(bodyInvoked).isTrue()
        assertThat(result.status).isEqualTo(RunStatus.FAILED)
        assertThat(result.reason).isEqualTo(FailureCategory.WINDOW_CLOSED)
        verifyNoInteractions(requests)
        // 점유가 풀렸다면 같은 거래일을 다시 접수해도 JOB_ALREADY_RUNNING이 나지 않는다
        assertThat(pipeline.runNow(snapshot, today).reason).isEqualTo(FailureCategory.WINDOW_CLOSED)
        verify(runner, times(2)).execute(any(), any())
    }

    @Test
    fun `예약 스냅샷은 실제 실행 직전에 창을 다시 확인한다`() {
        val requests = mock<com.option.domain.collection.service.SnapshotCollector>()
        val snapshot = SnapshotJob(requests)
        var now = afterClose
        val clock = object : Clock() {
            override fun getZone() = ZoneOffset.UTC
            override fun withZone(zone: java.time.ZoneId?) = this
            override fun instant(): Instant = now
        }
        // 접수 뒤 다음 거래일이 열린 시점의 달력. 이게 없으면 창 검사가 열림을 알지 못한다
        val nextDay = today.plusDays(1)
        val calendar = calendar()
        whenever(calendar.calendar()).thenReturn(SessionCalendar(listOf(today.minusDays(3), today, nextDay)))
        whenever(calendar.openAt(nextDay)).thenReturn(Instant.parse("2026-11-03T14:30:00Z"))
        whenever(calendar.closeAt(nextDay)).thenReturn(Instant.parse("2026-11-03T21:00:00Z"))
        val runner = mock<JobRunner>()
        whenever(runner.start(snapshot, today)).thenReturn(RunContext(snapshot, today, afterClose))
        var bodyInvoked = false
        // 실제 JobRunner처럼 본문 예외를 실패 결과로 바꿔 돌려준다
        whenever(runner.execute(any(), any())).thenAnswer {
            now = Instant.parse("2026-11-03T14:30:00Z") // 접수 뒤 대기하는 사이 다음 개장
            bodyInvoked = true
            @Suppress("UNCHECKED_CAST")
            val body = it.getArgument<(RunContext) -> Unit>(1)
            try {
                body(it.getArgument(0))
                JobResult(UUID.randomUUID(), RunStatus.SUCCESS, null)
            } catch (e: Exception) {
                JobResult(UUID.randomUUID(), RunStatus.FAILED, FailureCategory.of(e))
            }
        }
        val pipeline = PipelineService(runner, mock(), mock(), mock(), calendar, mock(), mock(), clock)

        val result = pipeline.runNow(snapshot, today)

        assertThat(bodyInvoked).isTrue()
        assertThat(result.status).isEqualTo(RunStatus.FAILED)
        assertThat(result.reason).isEqualTo(FailureCategory.WINDOW_CLOSED)
        verifyNoInteractions(requests)
    }

    @Test
    fun `같은 거래일의 발표 확정은 동시에 들어가지 않는다`() {
        val publishService = mock<PublishService>()
        val inside = AtomicInteger()
        val maxInside = AtomicInteger()
        whenever(publishService.publish(today)).thenAnswer {
            maxInside.accumulateAndGet(inside.incrementAndGet(), ::maxOf)
            Thread.sleep(100)
            inside.decrementAndGet()
            null
        }
        val pipeline = PipelineService(mock(), publishService, mock(), mock(), calendar(), mock(), mock(), Clock.fixed(afterClose, ZoneOffset.UTC))
        val pool = Executors.newFixedThreadPool(2)

        try {
            listOf(pool.submit { pipeline.publish(today) }, pool.submit { pipeline.publish(today) }).forEach { it.get() }
        } finally {
            pool.shutdownNow()
        }

        assertThat(maxInside.get()).isEqualTo(1)
    }

    @Test
    fun `판단 기록 붙이기가 실패해도 발표하면 LIVE 과거 성적은 비운다`() {
        val journalService = mock<JournalService>()
        val hitRateService = mock<HitRateService>()
        whenever(journalService.attachPublication(today)).thenThrow(IllegalStateException("boom"))
        val pipeline = PipelineService(mock(), mock(), journalService, hitRateService, calendar(), mock(), mock(), Clock.fixed(afterClose, ZoneOffset.UTC))

        assertThrows<IllegalStateException> { pipeline.publish(today) }

        verify(hitRateService).clearCache(HitRateMode.LIVE)
        verifyNoMoreInteractions(hitRateService)
    }
}
