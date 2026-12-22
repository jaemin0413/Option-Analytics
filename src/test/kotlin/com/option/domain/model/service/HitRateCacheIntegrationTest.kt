package com.option.domain.model.service

import com.option.domain.market.entity.Instrument
import com.option.domain.market.repository.InstrumentRepository
import com.option.domain.market.vo.SymbolGroup
import com.option.domain.model.entity.ForwardReturn
import com.option.domain.model.entity.Publication
import com.option.domain.model.repository.ForwardReturnBatchRepository
import com.option.domain.model.repository.HitRateQueryRepository
import com.option.domain.model.repository.PublicationRepository
import com.option.domain.model.vo.HitRateMode
import com.option.domain.model.vo.PublicationStatus
import com.option.support.IntegrationTest
import com.zaxxer.hikari.HikariDataSource
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doCallRealMethod
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.time.Instant
import java.time.LocalDate
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

class HitRateCacheIntegrationTest : IntegrationTest() {
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var dataSource: DataSource
    @Autowired lateinit var hitRateService: HitRateService
    @Autowired lateinit var instruments: InstrumentRepository
    @Autowired lateinit var publications: PublicationRepository
    @Autowired lateinit var forwardReturns: ForwardReturnBatchRepository
    @MockitoSpyBean lateinit var repository: HitRateQueryRepository

    private val sessions = listOf(LocalDate.of(2026, 9, 1), LocalDate.of(2026, 9, 2), LocalDate.of(2026, 9, 3))
    private val symbols = listOf("SPY", "AAA")

    @BeforeEach
    fun seed() {
        jdbc.execute("TRUNCATE ta_score, forward_return, score, ticker_daily_metric, publication, instrument RESTART IDENTITY CASCADE")
        hitRateService.clearCache()
        symbols.forEach { instruments.save(Instrument(symbol = it, name = it, symbolGroup = SymbolGroup.STOCK, inSp500 = true, asOfDate = sessions[0])) }
        forwardReturns.insertAll(symbols.flatMap { symbol -> sessions.map { ForwardReturn(symbol = symbol, baseSession = it, r1 = 0.01, r5 = 0.02, r20 = 0.03) } })
        for (status in listOf(PublicationStatus.PUBLISHED, PublicationStatus.BACKFILL)) {
            sessions.forEach { session ->
                val id = publications.save(Publication(sessionDate = session, modelVersion = "test", status = status, publishedAt = Instant.EPOCH)).publicationId!!
                symbols.forEach { symbol ->
                    jdbc.update(
                        """
                        INSERT INTO ta_score (publication_id, symbol, score, raw_score, factor, grade, valid_count, up_count, neutral_count,
                            down_count, split, rules_version, calib_version, events, votes, values, extras, created_at, updated_at)
                        VALUES (?, ?, 10, 10, 1, 'UP', 8, 0, 0, 0, false, 'ta-rules-v1', 'calib-v1', '[]'::jsonb, '{}'::jsonb, '{}'::jsonb, '{}'::jsonb, now(), now())
                        """,
                        id, symbol,
                    )
                }
            }
        }
    }

    private fun get(horizon: Int = 5, mode: HitRateMode = HitRateMode.LIVE) = hitRateService.getHitRates(horizon, mode, null, null, null, null)

    private fun <T> start(body: () -> T): Pair<Thread, FutureTask<T>> {
        val task = FutureTask(body)
        val thread = Thread(task)
        thread.start()
        return thread to task
    }

    private fun errorOf(task: FutureTask<*>): Throwable? = try {
        task.get(10, TimeUnit.SECONDS)
        null
    } catch (e: ExecutionException) {
        e.cause
    }

    // 남이 계산 중인 결과를 기다리는 상태가 될 때까지 본다
    private fun awaitWaiting(thread: Thread) {
        val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (thread.stackTrace.none { it.className == CompletableFuture::class.java.name && it.methodName == "get" }) {
            check(System.nanoTime() < limit) { "기다리는 상태가 아니다" }
            Thread.onSpinWait()
        }
    }

    @Test
    fun `캐시가 있으면 무거운 조회 없이 SPY 현재값만 커넥션 하나로 읽는다`() {
        val pool = dataSource as HikariDataSource
        val active = CopyOnWriteArrayList<Int>()
        val inTransaction = CopyOnWriteArrayList<Boolean>()
        doAnswer {
            val values = it.callRealMethod()
            active += pool.hikariPoolMXBean.activeConnections
            inTransaction += TransactionSynchronizationManager.isActualTransactionActive()
            values
        }.whenever(repository).findSpyValues(any())

        assertThat(get()).isEqualTo(get())

        verify(repository, times(1)).findLastScoredSession()
        verify(repository, times(1)).forEachSample(any(), any())
        verify(repository, times(1)).findCards(any())
        assertThat(active).containsExactly(1, 1)
        assertThat(inTransaction).containsExactly(true, true)
    }

    @Test
    fun `캐시 히트가 풀보다 많이 몰려도 모두 성공한다`() {
        get()
        val go = CountDownLatch(1)
        val requests = (1..30).map { start { go.await(); get() } }

        go.countDown()

        val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        requests.forEach { assertThat(it.second.get(limit - System.nanoTime(), TimeUnit.NANOSECONDS).all).isEqualTo(6) }
    }

    @Test
    fun `같은 조건이 동시에 오면 한 번만 계산해 결과를 나눠 받는다`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        doAnswer {
            entered.countDown()
            release.await(10, TimeUnit.SECONDS)
            it.callRealMethod()
        }.whenever(repository).findCards(any())

        val leader = start { get() }
        try {
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue
            val waiters = (1..3).map { start { get() } }
            waiters.forEach { awaitWaiting(it.first) }
            release.countDown()

            val first = leader.second.get(10, TimeUnit.SECONDS)
            assertThat(waiters.map { it.second.get(10, TimeUnit.SECONDS) }).allMatch { it.grades === first.grades }
            verify(repository, times(1)).forEachSample(any(), any())
        } finally {
            release.countDown()
        }
    }

    @Test
    fun `계산이 실패하면 기다리던 요청도 같은 실패를 받고 다음 요청은 다시 계산한다`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        doAnswer {
            entered.countDown()
            release.await(10, TimeUnit.SECONDS)
            throw IllegalStateException("boom")
        }.whenever(repository).findCards(any())

        val leader = start { get() }
        try {
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue
            val waiters = (1..3).map { start { get() } }
            waiters.forEach { awaitWaiting(it.first) }
            release.countDown()

            val error = errorOf(leader.second)
            assertThat(error).hasMessageContaining("boom")
            assertThat(waiters.map { errorOf(it.second) }).allMatch { it === error }
            verify(repository, times(1)).forEachSample(any(), any())

            doCallRealMethod().whenever(repository).findCards(any())
            assertThat(get().all).isEqualTo(6)
            verify(repository, times(2)).forEachSample(any(), any())
        } finally {
            release.countDown()
        }
    }

    @Test
    fun `비우는 동안 돌던 계산의 옛 결과는 새 캐시에 남지 않는다`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        doAnswer {
            entered.countDown()
            release.await(10, TimeUnit.SECONDS)
            it.callRealMethod()
        }.whenever(repository).findCards(any())

        val old = start { get() }
        try {
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue
            jdbc.update("DELETE FROM ta_score WHERE symbol = 'AAA'")
            hitRateService.clearCache()
            release.countDown()
            assertThat(old.second.get(10, TimeUnit.SECONDS).all).isEqualTo(6)

            val fresh = get()
            assertThat(fresh.all).isEqualTo(3)
            assertThat(get().grades).isSameAs(fresh.grades)
        } finally {
            release.countDown()
        }
    }

    @Test
    fun `LIVE만 비우면 BACKTEST 캐시는 남는다`() {
        val live = get()
        val backtest = get(mode = HitRateMode.BACKTEST)

        hitRateService.clearCache(HitRateMode.LIVE)

        assertThat(get().grades).isNotSameAs(live.grades)
        assertThat(get(mode = HitRateMode.BACKTEST).grades).isSameAs(backtest.grades)
    }
}
