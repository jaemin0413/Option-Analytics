package com.option.domain.journal.service

import com.option.domain.journal.dto.request.JournalRequest
import com.option.domain.journal.dto.response.AppJudgmentResponse
import com.option.domain.journal.dto.response.JournalListResponse
import com.option.domain.journal.dto.response.JournalResponse
import com.option.domain.journal.entity.Journal
import com.option.domain.journal.repository.JournalRepository
import com.option.domain.journal.repository.JournalResultQueryRepository
import com.option.domain.journal.vo.JournalDirection
import com.option.domain.market.repository.InstrumentRepository
import com.option.domain.market.repository.MarketSessionRepository
import com.option.domain.market.service.TradingCalendarService
import com.option.domain.market.util.SessionCalendar
import com.option.domain.model.calculator.HitRateCalculator
import com.option.domain.model.entity.Publication
import com.option.domain.model.repository.PublicationRepository
import com.option.domain.model.repository.TaScoreRepository
import com.option.domain.model.vo.PublicationStatus
import com.option.global.apiPayLoad.error.JournalErrorCode
import com.option.global.apiPayLoad.error.ModelErrorCode
import com.option.global.apiPayLoad.exception.BusinessException
import org.springframework.data.domain.PageRequest
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Instant
import java.time.LocalDate

@Service
@Transactional(readOnly = true)
class JournalService(
    private val journalRepository: JournalRepository,
    private val journalResultQueryRepository: JournalResultQueryRepository,
    private val instrumentRepository: InstrumentRepository,
    private val marketSessionRepository: MarketSessionRepository,
    private val publicationRepository: PublicationRepository,
    private val taScoreRepository: TaScoreRepository,
    private val tradingCalendarService: TradingCalendarService,
    private val clock: Clock,
) {
    // 다음 정규장 열리면 수정 금지. 그날 기준 발표가 이미 나와 있으면 바로 붙인다
    @Transactional
    fun save(userId: Long, request: JournalRequest): JournalResponse {
        val symbol = request.symbol.uppercase()
        if (instrumentRepository.findBySymbol(symbol) == null) {
            throw BusinessException(ModelErrorCode.TICKER_NOT_FOUND, mapOf("symbol" to symbol))
        }
        val openAt = tradingCalendarService.openAt(request.targetSession)
            ?: throw BusinessException(JournalErrorCode.JOURNAL_NOT_TRADING_SESSION, mapOf("session" to request.targetSession))
        if (!clock.instant().isBefore(openAt)) {
            throw BusinessException(JournalErrorCode.JOURNAL_CLOSED, mapOf("session" to request.targetSession))
        }
        val entry = journalRepository.findByUserIdAndSymbolAndTargetSession(userId, symbol, request.targetSession)
            ?: journalRepository.save(
                Journal(userId = userId, symbol = symbol, targetSession = request.targetSession, direction = request.direction, direction5 = request.direction5, memo = request.memo),
            )
        entry.direction = request.direction
        entry.direction5 = request.direction5
        entry.memo = request.memo
        val calendar = tradingCalendarService.calendar()
        if (entry.publicationId == null) {
            entry.publicationId = publishedIdOf(calendar.prev(entry.targetSession))
        }
        return toResponses(listOf(entry), calendar).single()
    }

    // 발표가 나온 뒤 pipeline이 부른다. 발표 전에 저장해 비어 있던 기록에 발표를 채운다
    @Transactional
    fun attachPublication(base: LocalDate) {
        val target = tradingCalendarService.calendar().next(base) ?: return
        val publicationId = publishedIdOf(base) ?: return
        journalRepository.findByTargetSessionAndPublicationIdIsNull(target).forEach { it.publicationId = publicationId }
    }

    // 지금 기록할 세션과 최근 기록, 채점 끝난 건 결과도 같이
    fun getRecent(userId: Long, limit: Int): JournalListResponse {
        val calendar = tradingCalendarService.calendar()
        val target = marketSessionRepository.findFirstByOpenAtAfterOrderBySessionDate(clock.instant())?.sessionDate
        val previous = if (target == null) null else calendar.prev(target)
        // 직전 세션이 마감됐는데 그 세션 기준 발표가 아직 안 보이면 마감 안내를 낸다
        val closed = if (previous != null && visiblePublication(previous) == null) previous else null
        val entries = journalRepository.findByUserIdOrderByTargetSessionDescSymbolAsc(userId, PageRequest.of(0, limit.coerceIn(1, 500)))
        return JournalListResponse(target, if (target == null) null else fifthSession(calendar, target), closed, toResponses(entries, calendar))
    }

    // 기록마다 수익률 표와 점수 행을 읽어 응답으로 만든다
    private fun toResponses(entries: List<Journal>, calendar: SessionCalendar): List<JournalResponse> {
        val now = clock.instant()
        val keys = entries.mapNotNull { e ->
            val base = calendar.prev(e.targetSession)
            if (base == null) null else e.symbol to base
        }.toSet()
        val returns = journalResultQueryRepository.find(keys)
        val publications = publicationRepository.findAllById(entries.mapNotNull { it.publicationId }.toSet()).associateBy { it.publicationId }
        return entries.map { e ->
            val base = calendar.prev(e.targetSession)
            val ret = if (base == null) null else returns[e.symbol to base]
            JournalResponse(
                symbol = e.symbol,
                targetSession = e.targetSession,
                targetSession5 = fifthSession(calendar, e.targetSession),
                direction = e.direction,
                direction5 = e.direction5,
                memo = e.memo,
                actualReturn = percent(ret?.r1),
                actualReturn5 = percent(ret?.r5),
                hit = hitOf(e.direction, ret?.r1),
                hit5 = hitOf(e.direction5, ret?.r5),
                appJudgment = appJudgment(e, publications, now),
            )
        }
    }

    // 점수 행을 복사하지 않고 조회 때 읽는다. 발표 시각 전에는 숨긴다
    private fun appJudgment(entry: Journal, publications: Map<Long?, Publication>, now: Instant): AppJudgmentResponse? {
        val publication = publications[entry.publicationId] ?: return null
        val publishedAt = publication.publishedAt
        if (publishedAt == null || publishedAt.isAfter(now)) return null
        val row = taScoreRepository.findByPublicationIdAndSymbol(publication.publicationId!!, entry.symbol) ?: return null
        return AppJudgmentResponse.of(publication, row)
    }

    // 기준일 발표 중 공개 상태인 것의 id
    private fun publishedIdOf(base: LocalDate?): Long? {
        if (base == null) return null
        return publicationRepository.findFirstBySessionDateAndStatusOrderByPublicationIdDesc(base, PublicationStatus.PUBLISHED)?.publicationId
    }

    // 발표 시각이 지나 화면에 보이는 발표
    private fun visiblePublication(base: LocalDate): Publication? {
        val publication = publicationRepository.findFirstBySessionDateAndStatusOrderByPublicationIdDesc(base, PublicationStatus.PUBLISHED) ?: return null
        val publishedAt = publication.publishedAt
        return if (publishedAt != null && !publishedAt.isAfter(clock.instant())) publication else null
    }

    // 대상 세션의 기준일에서 5거래일 뒤. 대상 세션에서 4거래일 뒤다
    private fun fifthSession(calendar: SessionCalendar, target: LocalDate): LocalDate? {
        var day = target
        repeat(4) { day = calendar.next(day) ?: return null }
        return day
    }

    // 수익률은 표에 비율로 있고 API는 퍼센트다
    private fun percent(ratio: Double?): Double? = if (ratio == null) null else ratio * 100

    // 보류는 채점하지 않는다. 상승은 0보다 클 때, 하락은 0보다 작을 때만 맞음이다
    private fun hitOf(direction: JournalDirection, ratio: Double?): Boolean? {
        if (ratio == null || direction == JournalDirection.HOLD) return null
        return HitRateCalculator.isHit(if (direction == JournalDirection.UP) 1.0 else -1.0, ratio)
    }
}
