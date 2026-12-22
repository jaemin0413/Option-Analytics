package com.option.domain.pipeline.service

import com.option.domain.collection.job.Job
import com.option.domain.collection.service.JobResult
import com.option.domain.collection.service.JobRunner
import com.option.domain.collection.service.RunContext
import com.option.domain.collection.vo.DiskRule
import com.option.domain.collection.vo.RunStatus
import com.option.global.apiPayLoad.error.CollectionErrorCode
import com.option.global.apiPayLoad.exception.BusinessException
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.springframework.core.task.TaskExecutor
import org.springframework.core.task.TaskRejectedException
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

// 이름은 클래스 이름에서 나오므로 alpha, beta
class AlphaJob : Job {
    override val background = true
    override val diskRule = DiskRule.NONE
    override fun run(context: RunContext) = Unit
}

class BetaJob : Job {
    override val background = true
    override val diskRule = DiskRule.NONE
    override fun run(context: RunContext) = Unit
}

class PipelineDedupTest {
    private val now = Instant.parse("2026-11-02T12:00:00Z")
    private val session = LocalDate.of(2026, 11, 2)
    private val queued = mutableListOf<Runnable>()
    private val queueingExecutor = TaskExecutor { queued += it }
    private val runner = mock<JobRunner>().also { runner ->
        whenever(runner.start(any(), any())).thenAnswer { RunContext(it.getArgument(0), it.getArgument(1), now) }
        whenever(runner.execute(any(), any())).thenAnswer {
            JobResult(it.getArgument<RunContext>(0).runId, RunStatus.SUCCESS, null)
        }
    }

    private fun pipeline(executor: TaskExecutor = queueingExecutor) =
        PipelineService(runner, mock(), mock(), mock(), mock(), executor, executor, Clock.fixed(now, java.time.ZoneOffset.UTC))

    @Test
    fun `대기 중인 같은 잡과 거래일은 기존 runId와 함께 거절하고 다른 잡은 허용한다`() {
        val pipeline = pipeline()
        val first = pipeline.runManual(AlphaJob(), session)

        val conflict = assertThrows<BusinessException> { pipeline.runManual(AlphaJob(), session) }

        assertThat(conflict.errorCode).isEqualTo(CollectionErrorCode.JOB_ALREADY_RUNNING)
        assertThat(conflict.detail).containsEntry("runId", first.runId)
        pipeline.runManual(BetaJob(), session)
        pipeline.runManual(AlphaJob(), session.plusDays(1))
        assertThat(queued).hasSize(3)
    }

    @Test
    fun `끝난 뒤에는 새 runId로 다시 받는다`() {
        val pipeline = pipeline()
        val first = pipeline.runManual(AlphaJob(), session)
        queued.single().run()

        val second = pipeline.runManual(AlphaJob(), session)

        assertThat(second.runId).isNotEqualTo(first.runId)
    }

    @Test
    fun `Error로 끝나도 점유를 푼다`() {
        whenever(runner.execute(any(), any())).thenThrow(AssertionError("boom"))
        val pipeline = pipeline()
        pipeline.runManual(AlphaJob(), session)

        assertThrows<AssertionError> { queued.single().run() }

        pipeline.runManual(AlphaJob(), session)
    }

    @Test
    fun `실행기가 거절하면 점유를 풀고 다시 받을 수 있다`() {
        val rejecting = AtomicInteger(1)
        val executor = TaskExecutor {
            if (rejecting.getAndDecrement() > 0) throw TaskRejectedException("full") else queued += it
        }
        val pipeline = pipeline(executor)

        val rejected = assertThrows<BusinessException> { pipeline.runManual(AlphaJob(), session) }

        assertThat(rejected.errorCode).isEqualTo(CollectionErrorCode.JOB_REJECTED)
        pipeline.runManual(AlphaJob(), session)
        assertThat(queued).hasSize(1)
    }

    @Test
    fun `동시에 같은 잡과 거래일을 요청하면 하나만 접수된다`() {
        val pipeline = pipeline(TaskExecutor { })
        val threads = 16
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(threads)
        val accepted = java.util.Collections.synchronizedList(mutableListOf<UUID>())
        val conflicts = AtomicInteger()
        try {
            val futures = (1..threads).map {
                pool.submit {
                    start.await()
                    try {
                        accepted += pipeline.runManual(AlphaJob(), session).runId
                    } catch (e: BusinessException) {
                        if (e.errorCode == CollectionErrorCode.JOB_ALREADY_RUNNING) conflicts.incrementAndGet() else throw e
                    }
                }
            }
            start.countDown()
            futures.forEach { it.get(10, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }

        assertThat(accepted).hasSize(1)
        assertThat(conflicts.get()).isEqualTo(threads - 1)
    }
}
