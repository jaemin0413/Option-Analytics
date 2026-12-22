package com.option.domain.pipeline.job

import com.option.domain.collection.service.JobRunner
import com.option.domain.collection.service.RunContext
import com.option.domain.market.service.TradingCalendarService
import com.option.domain.market.util.SessionCalendar
import com.option.domain.model.service.HitRateService
import com.option.domain.model.service.ScoringService
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoMoreInteractions
import org.mockito.kotlin.whenever
import java.time.Instant
import java.time.LocalDate

class StockJobTest {
    @Test
    fun `채점이 실패해도 과거 성적 캐시는 한 번 비운다`() {
        val session = LocalDate.of(2026, 11, 2)
        val calendar = mock<TradingCalendarService>()
        whenever(calendar.calendar()).thenReturn(SessionCalendar(listOf(session)))
        val scoringService = mock<ScoringService>()
        whenever(scoringService.scoreSession(session)).thenThrow(IllegalStateException("boom"))
        // 실패를 삼키지 않는 실행기로 두어 잡 본문이 예외로 끝나게 한다
        val runner = mock<JobRunner>()
        whenever(runner.auxiliary(any(), any(), any())).thenAnswer { it.getArgument<() -> Unit>(2)() }
        val hitRateService = mock<HitRateService>()
        val job = StockJob(mock(), scoringService, mock(), hitRateService, calendar, runner)

        assertThrows<IllegalStateException> { job.run(RunContext(job, session, Instant.EPOCH)) }

        verify(hitRateService).clearCache()
        verifyNoMoreInteractions(hitRateService)
    }
}
