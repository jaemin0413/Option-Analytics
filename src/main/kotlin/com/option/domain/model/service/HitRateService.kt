package com.option.domain.model.service

import com.option.domain.market.vo.SymbolGroup
import com.option.domain.model.calculator.HitRateCalculator
import com.option.domain.model.calculator.HitRateSample
import com.option.domain.model.dto.response.DistanceStat
import com.option.domain.model.dto.response.HitRateResponse
import com.option.domain.model.dto.response.RangeStat
import com.option.domain.model.dto.response.RangeStats
import com.option.domain.model.repository.HitRateCard
import com.option.domain.model.repository.HitRateQueryRepository
import com.option.domain.model.repository.PublicationRepository
import com.option.domain.model.vo.HitRateEvent
import com.option.domain.model.vo.HitRateFilter
import com.option.domain.model.vo.HitRateMode
import com.option.domain.model.vo.HitRateState
import com.option.domain.model.vo.Horizon
import com.option.domain.model.vo.ScoreSubjects
import com.option.global.apiPayLoad.error.CommonErrorCode
import com.option.global.apiPayLoad.error.ModelErrorCode
import com.option.global.apiPayLoad.exception.BusinessException
import com.option.global.properties.HitRateProperties
import org.slf4j.LoggerFactory
import org.springframework.dao.QueryTimeoutException
import org.springframework.stereotype.Service
import org.springframework.transaction.CannotCreateTransactionException
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.TransactionTimedOutException
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

@Service
@Transactional(readOnly = true)
class HitRateService(
    private val hitRateQueryRepository: HitRateQueryRepository,
    private val publicationRepository: PublicationRepository,
    private val clock: Clock,
    private val properties: HitRateProperties,
    transactionManager: PlatformTransactionManager,
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    // 모드별 캐시. 비울 때 맵째 버려서, 비우기 전에 시작한 계산은 옛 맵에만 남는다
    // shortcut: 메모리에만 있어 다른 인스턴스는 못 비운다, 다중 인스턴스가 되면 공용 캐시나 알림이 필요하다
    private val caches = ConcurrentHashMap<HitRateMode, ConcurrentHashMap<HitRateFilter, CompletableFuture<HitRateResponse>>>()
    private val permits = Semaphore(MAX_CALCULATIONS)

    // 공용 TransactionTemplate 빈은 건드리지 않는다. 반복 읽기라 계산 결과 전체가 한 스냅샷에서 나온다
    private val calculationTransaction = TransactionTemplate(transactionManager)

    init {
        calculationTransaction.isReadOnly = true
        calculationTransaction.isolationLevel = TransactionDefinition.ISOLATION_REPEATABLE_READ
        calculationTransaction.timeout = properties.calculationTimeout.toSeconds().toInt()
    }

    private val spyTransaction = TransactionTemplate(transactionManager)

    init {
        spyTransaction.isReadOnly = true
        spyTransaction.timeout = SPY_TIMEOUT_SECONDS
    }

    // 조건 하나의 과거 성적 화면. 캐시가 있으면 무거운 조회도 긴 트랜잭션도 없다
    // SPY 현재값은 다음 발표 때 바뀌니 캐시 밖에서 요청마다 읽어 붙인다
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    fun getHitRates(
        horizon: Int,
        mode: HitRateMode,
        group: SymbolGroup?,
        event: HitRateEvent?,
        valid: Int?,
        state: HitRateState?,
    ): HitRateResponse {
        if (horizon !in HORIZONS || (valid != null && valid !in VALID_COUNTS)) {
            throw BusinessException(CommonErrorCode.INVALID_REQUEST)
        }
        val filter = HitRateFilter(horizon, mode, group, event, valid, state)
        val response = cached(filter)
        // 한 트랜잭션으로 묶지 않으면 요청 하나가 커넥션 두 개를 쥐어 풀이 서로를 기다린다
        val spyValues = inTransaction(spyTransaction, filter) {
            val publicationId = publicationRepository.findLatestVisible(clock.instant())?.publicationId
            if (publicationId == null) emptyMap() else hitRateQueryRepository.findSpyValues(publicationId)
        }
        return response.copy(experiments = response.experiments.map { it.copy(spyValue = spyValues[it.id]) })
    }

    // 발표, 일봉 수집, 백테스트가 끝나면 비운다. 모드를 안 주면 둘 다 비운다. 커넥션 없이 바로 끝난다
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    fun clearCache(mode: HitRateMode? = null) {
        if (mode == null) caches.clear() else caches.remove(mode)
    }

    // 같은 키는 처음 온 요청만 계산하고 나머지는 그 결과나 실패를 같이 받는다. 실패는 남기지 않는다
    private fun cached(filter: HitRateFilter): HitRateResponse {
        val cache = caches.computeIfAbsent(filter.mode) { ConcurrentHashMap() }
        val mine = CompletableFuture<HitRateResponse>()
        val running = cache.putIfAbsent(filter, mine)
        if (running != null) return await(running)
        try {
            val response = calculateWithLimit(filter)
            mine.complete(response)
            return response
        } catch (e: Throwable) {
            cache.remove(filter, mine)
            mine.completeExceptionally(e)
            throw e
        }
    }

    // 계산 중인 결과를 계산이 걸릴 수 있는 최대 시간까지만 기다린다
    private fun await(running: CompletableFuture<HitRateResponse>): HitRateResponse {
        val limit = properties.permitWait + properties.connectionWait + properties.calculationTimeout
        try {
            return running.get(limit.toMillis(), TimeUnit.MILLISECONDS)
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        } catch (e: TimeoutException) {
            throw BusinessException(ModelErrorCode.CALCULATION_TIMEOUT)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw BusinessException(ModelErrorCode.CALCULATION_BUSY)
        }
    }

    // 동시 계산 수와 계산 시간을 제한한다. 자리나 커넥션을 못 잡으면 503, 시간이 넘으면 504
    private fun calculateWithLimit(filter: HitRateFilter): HitRateResponse {
        val acquired = try {
            permits.tryAcquire(properties.permitWait.toMillis(), TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!acquired) throw BusinessException(ModelErrorCode.CALCULATION_BUSY)
        try {
            val requested = System.nanoTime()
            return inTransaction(calculationTransaction, filter) {
                val started = System.nanoTime()
                if (started - requested > properties.connectionWait.toNanos()) throw BusinessException(ModelErrorCode.CALCULATION_BUSY)
                calculate(filter, started + properties.calculationTimeout.toNanos())
            }
        } finally {
            permits.release()
        }
    }

    // 트랜잭션 안에서 실행하고 커넥션 부족과 시간 초과를 에러 코드로 바꾼다
    private fun <T : Any> inTransaction(transaction: TransactionTemplate, filter: HitRateFilter, block: () -> T): T {
        try {
            return transaction.execute { block() }!!
        } catch (e: CannotCreateTransactionException) {
            logger.warn("과거 성적 커넥션 없음 filter={}", filter, e)
            throw BusinessException(ModelErrorCode.CALCULATION_BUSY)
        } catch (e: QueryTimeoutException) {
            logger.warn("과거 성적 쿼리 시간 초과 filter={}", filter, e)
            throw BusinessException(ModelErrorCode.CALCULATION_TIMEOUT)
        } catch (e: TransactionTimedOutException) {
            logger.warn("과거 성적 트랜잭션 시간 초과 filter={}", filter, e)
            throw BusinessException(ModelErrorCode.CALCULATION_TIMEOUT)
        }
    }

    // 표본을 하루치씩 묶어 집계하고 범위와 맥스페인 카드를 붙인다. 읽기 트랜잭션 안에서 부른다
    private fun calculate(filter: HitRateFilter, deadline: Long): HitRateResponse {
        val asOf = hitRateQueryRepository.findLastScoredSession()
        val calculator = HitRateCalculator(filter.horizon, filter.mode == HitRateMode.BACKTEST)
        var day = mutableListOf<HitRateSample>()
        hitRateQueryRepository.forEachSample(filter) { row ->
            if (day.isNotEmpty() && day[0].session != row.session) {
                // 쿼리 타임아웃은 나눠 받는 중인 결과를 못 끊어서 하루치마다 직접 본다
                if (System.nanoTime() - deadline > 0) throw BusinessException(ModelErrorCode.CALCULATION_TIMEOUT)
                calculator.addDay(day)
                day = mutableListOf()
            }
            day += row
        }
        if (day.isNotEmpty()) calculator.addDay(day)

        val cards = hitRateQueryRepository.findCards(filter).associateBy { it.subject to it.horizon }
        val ranges = RangeStats(range(cards, Horizon.NEXT_DAY), range(cards, Horizon.WEEK))
        // 백테스트는 과거 미결제약정이 없어 맥스페인 거리를 평가하지 않는다
        val maxPain = if (filter.mode == HitRateMode.BACKTEST) null else distance(cards)
        return calculator.result(asOf, ranges, maxPain)
    }

    // 예상 범위 적중과 RV 범위 적중을 한 카드로 묶는다
    private fun range(cards: Map<Pair<String, Horizon>, HitRateCard>, horizon: Horizon): RangeStat {
        val em = cards[ScoreSubjects.EXPECTED_MOVE to horizon]
        val rv = cards[ScoreSubjects.RV_RANGE to horizon]
        return RangeStat(em?.since, em?.until, em?.count ?: 0, em?.rate, rv?.rate, em?.width, rv?.width)
    }

    // 주간 만기 정산가와 맥스페인, 기준일 종가, 가까운 행사가 사이 거리
    private fun distance(cards: Map<Pair<String, Horizon>, HitRateCard>): DistanceStat {
        val pain = cards[ScoreSubjects.MAXPAIN to Horizon.WEEK]
        val close = cards[ScoreSubjects.MAXPAIN_BASE_SPOT to Horizon.WEEK]
        val strike = cards[ScoreSubjects.MAXPAIN_BASE_STRIKE to Horizon.WEEK]
        return DistanceStat(pain?.since, pain?.until, pain?.count ?: 0, pain?.distance, close?.distance, strike?.count ?: 0, strike?.distance)
    }

    companion object {
        private const val MAX_CALCULATIONS = 2

        private const val SPY_TIMEOUT_SECONDS = 5
        private val HORIZONS = setOf(1, 5, 20)
        private val VALID_COUNTS = setOf(6, 7, 8)
    }
}
