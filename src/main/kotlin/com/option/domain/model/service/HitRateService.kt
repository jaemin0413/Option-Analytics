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
import com.option.global.apiPayLoad.exception.BusinessException
import org.springframework.cache.CacheManager
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.LocalDate

@Service
@Transactional(readOnly = true)
class HitRateService(
    private val hitRateQueryRepository: HitRateQueryRepository,
    private val publicationRepository: PublicationRepository,
    private val clock: Clock,
    cacheManager: CacheManager,
) {
    private data class CacheKey(val filter: HitRateFilter, val asOf: LocalDate?)

    private val cache = cacheManager.getCache(CACHE)!!

    // 조건 하나의 과거 성적 화면. 반복 읽기 트랜잭션이라 응답 전체가 한 스냅샷에서 나온다
    // 캐시 키에 채점이 끝난 마지막 세션을 넣고, 같은 키가 동시에 오면 한 번만 계산한다
    // SPY 현재값은 다음 발표 때 바뀌니 캐시 밖에서 같은 스냅샷으로 읽어 붙인다
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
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
        val asOf = hitRateQueryRepository.findLastScoredSession()
        val response = cache.get(CacheKey(filter, asOf)) { calculate(filter, asOf) }!!
        val publicationId = publicationRepository.findLatestVisible(clock.instant())?.publicationId
        val spyValues = if (publicationId == null) emptyMap() else hitRateQueryRepository.findSpyValues(publicationId)
        return response.copy(experiments = response.experiments.map { it.copy(spyValue = spyValues[it.id]) })
    }

    // 일봉 채점이나 백테스트가 끝나면 비운다
    fun clearCache() = cache.clear()

    // 표본을 하루치씩 묶어 집계하고 범위와 맥스페인 카드를 붙인다
    private fun calculate(filter: HitRateFilter, asOf: LocalDate?): HitRateResponse {
        val calculator = HitRateCalculator(filter.horizon, filter.mode == HitRateMode.BACKTEST)
        var day = mutableListOf<HitRateSample>()
        hitRateQueryRepository.forEachSample(filter) { row ->
            if (day.isNotEmpty() && day[0].session != row.session) {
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
        const val CACHE = "hitRates"
        private val HORIZONS = setOf(1, 5, 20)
        private val VALID_COUNTS = setOf(6, 7, 8)
    }
}
