package com.option.domain.model.service

import com.option.domain.market.entity.StockDaily
import com.option.domain.market.repository.StockDailyRepository
import com.option.domain.market.service.TradingCalendarService
import com.option.domain.market.service.UniverseService
import com.option.domain.market.util.SessionCalendar
import com.option.domain.model.entity.Score
import com.option.domain.model.entity.TickerDailyMetric
import com.option.domain.model.repository.PublicationRepository
import com.option.domain.model.repository.ScoreBatchRepository
import com.option.domain.model.repository.ScoreRepository
import com.option.domain.model.repository.TickerDailyMetricRepository
import com.option.domain.model.vo.Horizon
import com.option.domain.model.vo.IvSource
import com.option.domain.model.vo.PublicationStatus
import com.option.domain.model.vo.ScoreSubjects
import com.option.domain.model.vo.Signal
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import java.time.LocalDate
import kotlin.math.abs
import kotlin.math.max

// 장 종료시 예상 범위와 맥스페인 거리 채점. 방향 적중과 기준선은 수익률 표로 조회할 때 낸다
@Service
class ScoringService(
    private val tickerDailyMetricRepository: TickerDailyMetricRepository,
    private val publicationRepository: PublicationRepository,
    private val scoreRepository: ScoreRepository,
    private val scoreBatchRepository: ScoreBatchRepository,
    private val stockDailyRepository: StockDailyRepository,
    private val tradingCalendarService: TradingCalendarService,
    private val universeService: UniverseService,
    private val hitRateService: HitRateService,
    private val transactionTemplate: TransactionTemplate,
) {
    private data class Key(val publicationId: Long?, val userId: Long?, val symbol: String, val subject: String, val horizon: Horizon)

    private inner class Scorer(session: LocalDate, private val prices: Map<Pair<String, LocalDate>, StockDaily>, val calendar: SessionCalendar) {
        val session = session
        val scores = mutableListOf<Score>()

        fun returnOf(symbol: String, from: LocalDate): Double? {
            val start = prices[symbol to from] ?: return null
            val end = prices[symbol to session] ?: return null
            return end.closeAdj / start.closeAdj - 1
        }

        fun price(symbol: String, date: LocalDate): StockDaily? = prices[symbol to date]
    }

    // 세선 저장 후 채점
    fun scoreSession(session: LocalDate): Int {
        val saved = transactionTemplate.execute {
            val calendar = tradingCalendarService.calendar()
            val metrics = tickerDailyMetricRepository.findPublishedByTarget(session)

            val dates = (metrics.map { it.baseSession } + listOf(session)).toSet()
            val prices = stockDailyRepository.findBySessionDateIn(dates).associateBy { it.symbol to it.sessionDate }
            val done = scoreRepository.findByTargetSession(session)
                .map { Key(it.publicationId, it.userId, it.symbol, it.subject, it.horizon) }
                .toSet()
            val backfillIds = metrics.map { it.publicationId }.distinct()
                .filter { publicationRepository.findById(it).orElse(null)?.status == PublicationStatus.BACKFILL }
                .toSet()
            val scorer = Scorer(session, prices, calendar)

            metrics.forEach { metric ->
                val source = if (metric.publicationId in backfillIds) IvSource.BACKFILL else IvSource.PROVIDER
                if (metric.targetSession == session) scoreMetric(scorer, metric, Horizon.NEXT_DAY, source)
                if (metric.weekTargetSession == session) scoreMetric(scorer, metric, Horizon.WEEK, source)
            }

            val fresh = scorer.scores.filter { Key(it.publicationId, it.userId, it.symbol, it.subject, it.horizon) !in done }
            scoreBatchRepository.insertAll(fresh)
            fresh.size
        } ?: 0
        // 커밋한 뒤에 비워야 옛 스냅샷으로 계산한 성적이 캐시에 다시 들어가지 않는다
        hitRateService.clearCache()
        return saved
    }

    // 지표 하나당 채점
    private fun scoreMetric(scorer: Scorer, metric: TickerDailyMetric, horizon: Horizon, source: IvSource) {
        val symbol = metric.symbol
        val base = metric.baseSession
        val ret = scorer.returnOf(symbol, base) ?: return
        val baseClose = metric.baseClose ?: scorer.price(symbol, base)?.closeRaw ?: return
        val event = if (horizon == Horizon.NEXT_DAY) metric.dayEvent else metric.weekEvent
        val id = metric.publicationId

        fun put(subject: String, prediction: Signal, hit: Boolean?, width: Double? = null, outside: Double? = null, distance: Double? = null) {
            add(scorer, id, symbol, subject, horizon, source, base, prediction, event, ret, hit, width, outside, distance)
        }

        val emWidth = if (horizon == Horizon.NEXT_DAY) metric.dayWidth else metric.weekWidth
        val rvWidth = if (horizon == Horizon.NEXT_DAY) metric.dayRvWidth else metric.weekRvWidth
        listOf(ScoreSubjects.EXPECTED_MOVE to emWidth, ScoreSubjects.RV_RANGE to rvWidth).forEach { (subject, width) ->
            if (width == null) {
                put(subject, Signal.NO_DATA, hit = null)
            } else {
                val move = abs(ret) * baseClose
                put(subject, Signal.IN_RANGE, hit = move <= width, width = width / baseClose, outside = max(0.0, move - width) / baseClose)
            }
        }

        // 과거 미결제약정이 없는 백필 발표는 맥스페인 거리를 채점하지 않는다
        val maxPain = metric.maxpainStrike
        if (source == IvSource.PROVIDER && horizon == Horizon.WEEK && metric.maxpainExpiry == scorer.session && maxPain != null) {
            val settle = baseClose * (1 + ret)
            put(ScoreSubjects.MAXPAIN, Signal.IN_RANGE, hit = null, distance = abs(settle - maxPain) / baseClose)
            put(ScoreSubjects.MAXPAIN_BASE_SPOT, Signal.IN_RANGE, hit = null, distance = abs(settle - baseClose) / baseClose)
            val nearestStrike = metric.maxpainNearestStrike
            if (nearestStrike != null) {
                put(ScoreSubjects.MAXPAIN_BASE_STRIKE, Signal.IN_RANGE, hit = null, distance = abs(settle - nearestStrike) / baseClose)
            }
        }
    }

    // 채점 결과 한 건씩 모아둠
    private fun add(
        scorer: Scorer,
        publicationId: Long?,
        symbol: String,
        subject: String,
        horizon: Horizon,
        source: IvSource,
        base: LocalDate,
        prediction: Signal,
        event: Boolean,
        actualReturn: Double,
        hit: Boolean?,
        width: Double? = null,
        outside: Double? = null,
        distance: Double? = null,
    ) {
        val noData = prediction == Signal.NO_DATA
        scorer.scores += Score(
            publicationId = publicationId,
            userId = null,
            symbol = symbol,
            symbolGroup = universeService.groupOf(symbol),
            subject = subject,
            horizon = horizon,
            ivSource = source,
            baseSession = base,
            targetSession = scorer.session,
            issuedWeekday = scorer.calendar.next(base)?.dayOfWeek?.value ?: 0,
            prediction = prediction,
            eventDay = event,
            actualReturn = actualReturn,
            hit = hit,
            width = if (noData) null else width,
            outsideError = outside,
            distance = distance,
        )
    }
}
