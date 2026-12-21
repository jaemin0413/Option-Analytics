package com.option.domain.collection.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.option.domain.collection.client.PublicDataClient
import com.option.domain.collection.job.Job
import com.option.domain.collection.vo.DiskRule
import com.option.domain.market.service.TradingCalendarService
import com.option.domain.market.service.UniverseService
import com.option.global.properties.CnnProperties
import com.option.global.properties.FinnhubProperties
import com.option.global.properties.FredProperties
import com.option.global.properties.PublicSourceProperties
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.time.Clock
import java.time.LocalDate
import java.util.concurrent.CancellationException

class ExternalSourceCollectorFailureTest {
    private val today = LocalDate.of(2026, 11, 13)
    private val client = mock<PublicDataClient>()
    private val universe = mock<UniverseService>()
    private val calendar = mock<TradingCalendarService>()
    private val runner = JobRunner(mock(), mock<DiskGuard> { on { isTooLow(any()) } doReturn false }, SimpleMeterRegistry(), Clock.systemUTC())
    private val job = object : Job {
        override val background = false
        override val diskRule = DiskRule.NONE
        override val name = "sample"
        override fun run(context: RunContext) {}
    }

    private fun collector(fallbackUrl: String = "https://mirror.invalid/x.csv", finnhubKey: String = "") = ExternalSourceCollector(
        client, mock(), mock(), mock(), mock(), universe, calendar,
        FinnhubProperties(finnhubKey), FredProperties(""), CnnProperties("ua"),
        PublicSourceProperties(cnnFearGreedFallbackUrl = fallbackUrl), ObjectMapper(), runner,
    )

    private fun failGet(error: Throwable) {
        // 체크 예외도 던질 수 있게 answer로 던진다
        whenever(client.get(any(), any(), any(), any(), any(), any(), any())).thenAnswer { throw error }
    }

    @AfterEach
    fun clearInterrupt() {
        Thread.interrupted()
    }

    @Test
    fun `CNN 직접 수집 중 인터럽트는 미러로 폴백하지 않고 올라간다`() {
        failGet(InterruptedException("stop"))

        assertThatThrownBy { collector().collectCnn(runner.start(job, today), today) }.isInstanceOf(InterruptedException::class.java)

        assertThat(Thread.currentThread().isInterrupted).isTrue()
        verify(client, org.mockito.kotlin.times(1)).get(any(), any(), any(), any(), any(), any(), any())
    }

    @Test
    fun `CNN 직접 수집 중 취소는 미러로 폴백하지 않고 올라간다`() {
        failGet(CancellationException("cancel"))

        assertThatThrownBy { collector().collectCnn(runner.start(job, today), today) }.isInstanceOf(CancellationException::class.java)

        verify(client, org.mockito.kotlin.times(1)).get(any(), any(), any(), any(), any(), any(), any())
    }

    @Test
    fun `CNN 폴백 실패 로그와 최종 실패에 URL과 키가 남지 않는다`() {
        failGet(IllegalStateException("boom https://secret.invalid/x?api_key=abc"))
        val context = runner.start(job, today)

        runner.auxiliary(context, "CNN:FEAR_GREED") { collector(fallbackUrl = "").collectCnn(context, today) }

        assertThat(context.auxFailed).isEqualTo(1)
        assertThat(context.failures.single().message).doesNotContain("secret.invalid", "abc")
    }

    @Test
    fun `실적일 준비 조회가 실패하면 부가 실패 한 건이고 핵심 집계는 그대로다`() {
        whenever(universe.symbols()).doThrow(IllegalStateException("db down"))
        val context = runner.start(job, today)

        collector(finnhubKey = "k").collectEarnings(context, today)

        assertThat(context.auxFailed).isEqualTo(1)
        assertThat(context.symbolsFailed).isEqualTo(0)
        assertThat(context.endReason).isNull()
    }
}
