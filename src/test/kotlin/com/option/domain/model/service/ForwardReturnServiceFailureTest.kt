package com.option.domain.model.service

import com.option.domain.collection.job.Job
import com.option.domain.collection.service.DiskGuard
import com.option.domain.collection.service.JobRunner
import com.option.domain.collection.service.RunContext
import com.option.domain.collection.vo.DiskRule
import com.option.domain.market.service.TradingCalendarService
import com.option.domain.market.service.UniverseService
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.time.Clock
import java.time.LocalDate

class ForwardReturnServiceFailureTest {
    private val runner = JobRunner(mock(), mock<DiskGuard> { on { isTooLow(any()) } doReturn false }, SimpleMeterRegistry(), Clock.systemUTC())
    private val job = object : Job {
        override val background = false
        override val diskRule = DiskRule.NONE
        override val name = "sample"
        override fun run(context: RunContext) {}
    }
    private val universe = mock<UniverseService>()
    private val calendar = mock<TradingCalendarService>()
    private val service = ForwardReturnService(mock(), mock(), universe, calendar, runner, mock())

    @Test
    fun `준비 조회가 실패하면 부가 실패 한 건으로 세고 던지지 않는다`() {
        whenever(universe.symbols()).doThrow(IllegalStateException("db down"))
        val context = runner.start(job, LocalDate.of(2026, 11, 13))

        service.refreshAll(context)

        assertThat(context.auxFailed).isEqualTo(1)
        assertThat(context.symbolsFailed).isEqualTo(0)
        assertThat(context.endReason).isNull()
    }
}
