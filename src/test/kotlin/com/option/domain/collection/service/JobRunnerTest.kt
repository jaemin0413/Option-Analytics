package com.option.domain.collection.service

import com.option.domain.collection.job.Job
import com.option.domain.collection.vo.DiskRule
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import java.time.Clock
import java.time.LocalDate

class JobRunnerTest {
    private val registry = SimpleMeterRegistry()
    private val diskGuard = mock<DiskGuard> { on { isTooLow(any()) } doReturn false }
    private val runner = JobRunner(mock(), diskGuard, registry, Clock.systemUTC())

    private val job = object : Job {
        override val background = false
        override val diskRule = DiskRule.NONE
        override val name = "sample"
        override fun run(context: RunContext) {}
    }

    @Test
    fun `작업 시간을 결과별로 나누고 적재 행 수를 센다`() {
        runner.execute(runner.start(job, LocalDate.of(2026, 11, 13))) { it.rowsWritten = 10 }
        runner.execute(runner.start(job, LocalDate.of(2026, 11, 13))) { it.symbolsFailed = 1 }
        runner.execute(runner.start(job, LocalDate.of(2026, 11, 13))) { error("boom") }

        listOf("success", "partial", "failed").forEach { result ->
            assertThat(registry.get("option.job").tag("result", result).timer().count()).isEqualTo(1)
        }
        assertThat(registry.get("option.rows").tag("job", "sample").counter().count()).isEqualTo(10.0)
    }

    @Test
    fun `여러 스레드로 돌아도 종목 수와 행 수가 빠짐없이 세진다`() {
        val context = runner.start(job, LocalDate.of(2026, 11, 13))
        val symbols = (1..300).map { "S$it" }

        runner.isolatedAll(context, symbols, 3) { symbol ->
            if (symbol.endsWith("7")) error("fail $symbol")
            synchronized(context) { context.rowsWritten += 2 }
        }

        assertThat(context.symbolsFailed).isEqualTo(30)
        assertThat(context.symbolsOk).isEqualTo(270)
        assertThat(context.rowsWritten).isEqualTo(540)
    }
}
