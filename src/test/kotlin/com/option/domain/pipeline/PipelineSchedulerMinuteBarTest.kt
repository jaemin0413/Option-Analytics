package com.option.domain.pipeline

import com.option.domain.market.service.TradingCalendarService
import com.option.domain.market.util.MarketTime
import com.option.domain.market.util.SessionCalendar
import com.option.domain.pipeline.job.MinuteBarJob
import com.option.domain.pipeline.scheduler.PipelineScheduler
import com.option.domain.pipeline.service.PipelineService
import com.option.global.properties.TradingProperties
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.time.Clock
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset

class PipelineSchedulerMinuteBarTest {
    private fun et(text: String) = LocalDateTime.parse(text).atZone(MarketTime.ET).toInstant()

    private fun runs(at: String, delayMinutes: Long = 16): Boolean {
        val regular = LocalDate.of(2026, 12, 23)
        val early = LocalDate.of(2026, 12, 24)
        val calendar = mock<TradingCalendarService>()
        whenever(calendar.calendar()).thenReturn(SessionCalendar(listOf(regular, early)))
        whenever(calendar.openAt(regular)).thenReturn(et("2026-12-23T09:30"))
        whenever(calendar.closeAt(regular)).thenReturn(et("2026-12-23T16:00"))
        whenever(calendar.openAt(early)).thenReturn(et("2026-12-24T09:30"))
        whenever(calendar.closeAt(early)).thenReturn(et("2026-12-24T13:00"))
        var ran = false
        val pipeline = mock<PipelineService> { on { runNow(any(), any()) }.thenAnswer { ran = true; null } }
        val job = mock<MinuteBarJob> { on { name }.thenReturn("minute-bar") }
        val properties = TradingProperties(minuteBar = TradingProperties.MinuteBar(delayMinutes = delayMinutes))
        PipelineScheduler(
            pipeline, mock(), mock(), mock(), mock(), job, properties, calendar, Clock.fixed(et(at), ZoneOffset.UTC),
        ).runMinuteBars()
        return ran
    }

    @Test
    fun `분봉 작업 종료에는 마지막 봉 지연과 만료 유예 및 재시도 시간을 포함한다`() {
        val expected = mapOf(
            "2026-12-23T09:45" to false, "2026-12-23T09:46" to true,
            "2026-12-23T16:25" to true, "2026-12-23T16:26" to false,
            "2026-12-23T16:25:00.005" to true, "2026-12-23T16:26:00.005" to false,
            "2026-12-24T13:25" to true, "2026-12-24T13:26" to false,
            "2026-12-25T11:00" to false,
        )

        assertThat(expected.mapValues { runs(it.key) }).isEqualTo(expected)
        assertThat(runs("2026-12-23T17:24", delayMinutes = 75)).isTrue()
        assertThat(runs("2026-12-23T17:25", delayMinutes = 75)).isFalse()
        assertThat(runs("2026-12-24T13:39", delayMinutes = 30)).isTrue()
        assertThat(runs("2026-12-24T13:40", delayMinutes = 30)).isFalse()
    }
}
