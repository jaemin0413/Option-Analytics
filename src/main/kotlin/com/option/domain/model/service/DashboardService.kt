package com.option.domain.model.service

import com.option.domain.market.entity.Instrument
import com.option.domain.market.repository.EventCalendarRepository
import com.option.domain.market.repository.InstrumentRepository
import com.option.domain.market.repository.MacroDailyRepository
import com.option.domain.market.service.TradingCalendarService
import com.option.domain.market.util.SessionCalendar
import com.option.domain.market.vo.MacroSeries
import com.option.domain.model.calculator.HitRateCalculator
import com.option.domain.model.calculator.ta.Grade
import com.option.domain.model.calculator.ta.TaScoreCalculator
import com.option.domain.model.dto.response.BreadthResponse
import com.option.domain.model.dto.response.DashboardResponse
import com.option.domain.model.dto.response.EventResponse
import com.option.domain.model.dto.response.GradeChangeResponse
import com.option.domain.model.dto.response.PublicationResponse
import com.option.domain.model.dto.response.ResultResponse
import com.option.domain.model.dto.response.RiskResponse
import com.option.domain.model.dto.response.SentimentResponse
import com.option.domain.model.dto.response.SummaryResponse
import com.option.domain.model.entity.Publication
import com.option.domain.model.entity.TaScore
import com.option.domain.model.repository.MarketRiskRepository
import com.option.domain.model.repository.PublicationRepository
import com.option.domain.model.repository.TaHistoryQueryRepository
import com.option.domain.model.repository.TaScoreRepository
import com.option.domain.model.repository.TickerDailyMetricRepository
import com.option.domain.model.vo.FearGreedRating
import com.option.domain.model.vo.PublicationStatus
import com.option.domain.model.vo.ResultOutcome
import com.option.global.apiPayLoad.error.ModelErrorCode
import com.option.global.apiPayLoad.exception.BusinessException
import com.option.global.properties.UniverseProperties
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.LocalDate
import kotlin.math.abs

// 오늘 시장 화면. 마지막 공개 발표 하나를 기준으로 모은다
@Service
@Transactional(readOnly = true)
class DashboardService(
    private val publicationRepository: PublicationRepository,
    private val taScoreRepository: TaScoreRepository,
    private val tickerDailyMetricRepository: TickerDailyMetricRepository,
    private val marketRiskRepository: MarketRiskRepository,
    private val taHistoryQueryRepository: TaHistoryQueryRepository,
    private val macroDailyRepository: MacroDailyRepository,
    private val eventCalendarRepository: EventCalendarRepository,
    private val instrumentRepository: InstrumentRepository,
    private val tradingCalendarService: TradingCalendarService,
    private val universeProperties: UniverseProperties,
    private val clock: Clock,
) {
    // 오늘 시장 응답 전체. 공개 발표가 하나도 없으면 M001
    fun getDashboard(): DashboardResponse {
        val publication = publicationRepository.findLatestVisible(clock.instant())
            ?: throw BusinessException(ModelErrorCode.PUBLICATION_NOT_FOUND)
        val id = publication.publicationId!!
        val base = publication.sessionDate
        val prior = prior(base)
        val calendar = tradingCalendarService.calendar()
        val instruments = instrumentRepository.findAll().associateBy { it.symbol }
        val today = taScoreRepository.findByPublicationId(id).associateBy { it.symbol }
        val etfs = universeProperties.indexEtfs + universeProperties.sectorEtfs
        val closes = tickerDailyMetricRepository.findByPublicationIdAndSymbolIn(id, etfs).associate { it.symbol to it.baseClose }

        return DashboardResponse(
            publication = PublicationResponse.of(publication, calendar),
            indices = summaries(universeProperties.indexEtfs, today, instruments, closes),
            sectors = summaries(universeProperties.sectorEtfs, today, instruments, closes),
            changes = changes(prior, today, instruments),
            changesSince = prior?.sessionDate,
            results = results(base, calendar),
            sentiment = sentiment(base),
            breadth = breadth(publication),
            events = events(base, calendar),
            risk = RiskResponse.of(marketRiskRepository.findByPublicationId(id), base),
        )
    }

    // 설정 순서대로, 점수 행이 있는 종목만
    private fun summaries(
        symbols: List<String>,
        today: Map<String, TaScore>,
        instruments: Map<String, Instrument>,
        closes: Map<String, Double?>,
    ): List<SummaryResponse> {
        val result = mutableListOf<SummaryResponse>()
        for (symbol in symbols) {
            val row = today[symbol] ?: continue
            val instrument = instruments[symbol] ?: continue
            result += SummaryResponse.of(row, instrument, closes[symbol])
        }
        return result
    }

    // 등급 변화가 비교하는 마지막 공개 발표
    private fun prior(base: LocalDate): Publication? =
        publicationRepository.findFirstBySessionDateLessThanAndStatusOrderBySessionDateDescPublicationIdDesc(base, PublicationStatus.PUBLISHED)

    // 직전 공개 발표와 등급이 다른 종목만, 점수 변화가 큰 순. 직전 행이 없는 종목은 뺀다
    private fun changes(prior: Publication?, today: Map<String, TaScore>, instruments: Map<String, Instrument>): List<GradeChangeResponse> {
        if (prior == null) return emptyList()
        val before = taScoreRepository.findByPublicationId(prior.publicationId!!).associateBy { it.symbol }
        val changed = mutableListOf<GradeChangeResponse>()
        for (row in today.values) {
            val old = before[row.symbol] ?: continue
            val instrument = instruments[row.symbol] ?: continue
            if (old.grade != row.grade) changed += GradeChangeResponse.of(instrument, old, row)
        }
        val bySize = compareByDescending<GradeChangeResponse> { abs(it.current.score - it.prior.score) }
        return changed.sortedWith(bySize.thenBy { it.symbol })
    }

    // SPY의 가장 최근에 채점된 1일, 5일 판단
    // 장 마감 뒤 채점되면 대상 세션이 발표 기준일보다 뒤가 되어 결과 카드가 보인다
    private fun results(base: LocalDate, calendar: SessionCalendar): List<ResultResponse> {
        val result = mutableListOf<ResultResponse>()
        for (horizon in listOf(1, 5)) {
            val judged = taHistoryQueryRepository.findLatestScored(RESULT_SYMBOL, horizon == 5, base) ?: continue
            val target = TaScoreCalculator.eventWindow(calendar, judged.baseSession).getOrNull(horizon - 1) ?: continue
            result += ResultResponse(
                horizon = horizon,
                baseSession = judged.baseSession,
                targetSession = target,
                grade = judged.grade,
                score = judged.score,
                actualReturn = judged.ret * 100,
                outcome = outcome(judged.grade, judged.ret),
            )
        }
        return result
    }

    // 기준일까지 가장 최근 CNN 값
    private fun sentiment(base: LocalDate): SentimentResponse? {
        val row = macroDailyRepository.findFirstBySeriesAndObsDateLessThanEqualOrderByObsDateDesc(MacroSeries.CNN_FEAR_GREED, base)
            ?: return null
        // 수집한 날은 CNN 글자를 쓰고, 글자가 없는 seed 행만 값에서 CNN 경계로 구간을 낸다
        return SentimentResponse(row.value, row.obsDate, FearGreedRating.fromCnn(row.rating) ?: FearGreedRating.of(row.value))
    }

    // 발표 때 센 수를 읽는다. 표본이 모자랐거나 열이 빈 이전 발표는 다시 세지 않고 null
    private fun breadth(publication: Publication): BreadthResponse? {
        val above = publication.breadthAbove ?: return null
        val counted = publication.breadthCounted ?: return null
        if (counted == 0) return null
        return BreadthResponse(above * 100.0 / counted, above, counted, publication.sessionDate)
    }

    // 점수 계수와 같은 창 안의 거시 일정. 거시 일정은 symbol이 빈 문자열이다
    private fun events(base: LocalDate, calendar: SessionCalendar): List<EventResponse> {
        val window = TaScoreCalculator.eventWindow(calendar, base)
        if (window.isEmpty()) return emptyList()
        return eventCalendarRepository.findByEventDateBetweenAndSymbolInOrderByEventDate(window.first(), window.last(), listOf(""))
            .filter { it.eventDate in window }
            .map(EventResponse::from)
    }

    // 상승 쪽은 올랐을 때, 하락 쪽은 내렸을 때 맞음이다. 중립과 참고값은 채점하지 않는다
    private fun outcome(grade: Grade, ret: Double): ResultOutcome {
        val hit = when (grade) {
            Grade.UP, Grade.STRONG_UP -> HitRateCalculator.isHit(1.0, ret)
            Grade.DOWN, Grade.STRONG_DOWN -> HitRateCalculator.isHit(-1.0, ret)
            Grade.NEUTRAL -> return ResultOutcome.NEUTRAL
            Grade.REFERENCE -> return ResultOutcome.REFERENCE
        }
        return if (hit) ResultOutcome.HIT else ResultOutcome.MISS
    }

    private companion object {
        const val RESULT_SYMBOL = "SPY"
    }
}
