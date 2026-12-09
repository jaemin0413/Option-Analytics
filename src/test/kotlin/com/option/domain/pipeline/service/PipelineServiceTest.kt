package com.option.domain.pipeline.service

import com.option.domain.collection.service.JobRunner
import com.option.domain.collection.service.RunContext
import com.option.domain.market.service.TradingCalendarService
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
}
