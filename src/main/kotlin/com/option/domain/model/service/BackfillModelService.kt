package com.option.domain.model.service

import com.option.domain.market.service.UniverseService
import com.option.domain.collection.service.JobRunner
import com.option.domain.collection.service.RunContext
import com.option.domain.market.entity.EventCalendar
import com.option.domain.market.entity.OptionDaily
import com.option.domain.market.repository.EventCalendarRepository
import com.option.domain.market.repository.MacroDailyRepository
import com.option.domain.market.repository.OptionDailyRepository
import com.option.domain.market.repository.StockDailyRepository
import com.option.domain.market.service.TradingCalendarService
import com.option.domain.market.vo.EventType
import com.option.domain.market.vo.Feeds
import com.option.domain.market.vo.MacroSeries
import com.option.domain.market.util.SessionCalendar
import com.option.domain.model.calculator.AtmIv
import com.option.domain.model.calculator.BlackScholes
import com.option.domain.model.calculator.ExpectedMoveCalculator
import com.option.domain.model.calculator.ExpiryPicker
import com.option.domain.model.calculator.OptionRow
import com.option.domain.model.calculator.PcrCalculator
import com.option.domain.model.calculator.RealizedVolCalculator
import com.option.domain.model.calculator.ta.OutsideInputs
import com.option.domain.model.calculator.ta.TaRules
import com.option.domain.model.calculator.ta.TaScoreCalculator
import com.option.domain.model.entity.Publication
import com.option.domain.model.entity.TaScore
import com.option.domain.model.entity.TickerDailyMetric
import com.option.domain.model.repository.PublicationRepository
import com.option.domain.model.repository.TaScoreBatchRepository
import com.option.domain.model.repository.TaScoreRepository
import com.option.domain.model.repository.TickerDailyMetricBatchRepository
import com.option.domain.model.repository.TickerDailyMetricRepository
import com.option.domain.model.vo.ModelVersions
import com.option.domain.model.vo.PublicationStatus
import org.springframework.data.domain.PageRequest
import jakarta.persistence.EntityManager
import org.springframework.stereotype.Service
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlin.math.abs

// 과거 지표 계산. oi랑 그릭스가 없어서 따로 계산해야댐
// 백필 발표마다 일봉 기술적 분석 점수도 만든다. 이게 과거 성적의 백테스트다
@Service
class BackfillModelService(
    private val publicationRepository: PublicationRepository,
    private val tickerDailyMetricRepository: TickerDailyMetricRepository,
    private val tickerDailyMetricBatchRepository: TickerDailyMetricBatchRepository,
    private val taScoreRepository: TaScoreRepository,
    private val taScoreBatchRepository: TaScoreBatchRepository,
    private val optionDailyRepository: OptionDailyRepository,
    private val stockDailyRepository: StockDailyRepository,
    private val macroDailyRepository: MacroDailyRepository,
    private val eventCalendarRepository: EventCalendarRepository,
    private val tradingCalendarService: TradingCalendarService,
    private val scoringService: ScoringService,
    private val hitRateService: HitRateService,
    private val taSeriesService: TaSeriesService,
    private val universeService: UniverseService,
    private val jobRunner: JobRunner,
    private val entityManager: EntityManager,
) {
    // 거래일마다 옵션 지표를 역산해 백필 발표를 만들고 채점한 뒤 백테스트 점수를 만든다
    fun compute(context: RunContext) {
        val calendar = tradingCalendarService.calendar()

        val sessions = optionDailyRepository.findSessions(Feeds.OPRA).filter { calendar.isSession(it) }
        context.symbolsTotal = sessions.size
        sessions.forEach { session ->
            jobRunner.isolated(context, session.toString()) {
                computeSession(context, session, calendar)
            }
        }

        sessions.mapNotNull { calendar.next(it) }.forEach { target ->
            jobRunner.isolated(context, "score:$target") {
                context.rowsWritten += scoringService.scoreSession(target)
            }
        }

        computeTaScores(context, calendar)
        // 백테스트가 끝나면 과거 성적을 새 행으로 다시 계산하게 한다
        hitRateService.clearCache()
    }

    // 백테스트 TA 행을 전부 지우고 캐시를 비운다. 버전을 안 바꾸고 규칙만 고쳤을 때 쓴다
    fun resetBacktest(context: RunContext) {
        context.rowsWritten += jobRunner.inTransaction(context) { taScoreBatchRepository.deleteBackfill() }
        // 안 비우면 asOf가 그대로라서 지운 행이 캐시에 남는다
        hitRateService.clearCache()
    }

    // 날짜마다 같은 시장 입력
    private data class DayInputs(val fearGreed: Double?, val breadth: Double?, val events: List<EventType>)

    // 백필 발표마다 기술적 분석 점수. 시장 입력은 날짜마다 한 번 만들고 실패는 종목 단위로 격리한다
    // 이미 만든 발표는 건너뛰어서 중간에 멈춰도 다시 돌리면 이어서 만든다
    private fun computeTaScores(context: RunContext, calendar: SessionCalendar) {
        // shortcut: 규칙이나 calib 버전이 지금과 다른 백테스트 행만 지우고 다시 만든다, 버전을 안 바꾸고 다시 만들려면 backtest-reset 잡으로 전부 지운다
        jobRunner.inTransaction(context) {
            taScoreBatchRepository.deleteOutdatedBackfill(TaRules.RULES_VERSION, TaRules.CALIBRATION_VERSION)
        }
        val publications = publicationRepository.findByStatusOrderBySessionDate(PublicationStatus.BACKFILL)
        if (publications.isEmpty()) return

        // 과거 실적일이 없어서 백테스트는 거시 일정만 반영한다
        val macroEvents = eventCalendarRepository.findAll().filter { it.eventType != EventType.EARNINGS }
        // 시장 입력은 할 일이 있는 날짜만 처음 쓸 때 만든다
        val days = HashMap<Long, DayInputs>()
        val dayOf = { p: Publication -> days.getOrPut(p.publicationId!!) { dayInputs(p.sessionDate, calendar, macroEvents) } }
        for (symbol in universeService.symbols()) {
            jobRunner.isolated(context, "ta:$symbol") {
                computeTaSymbol(context, symbol, publications, dayOf)
            }
        }
    }

    private fun dayInputs(base: LocalDate, calendar: SessionCalendar, macroEvents: List<EventCalendar>): DayInputs {
        val window = TaScoreCalculator.eventWindow(calendar, base)
        val types = macroEvents.filter { it.eventDate in window }.map { it.eventType }.distinct()
        return DayInputs(taSeriesService.fearGreed(base), taSeriesService.breadth(base, calendar).percentAboveSma50, types)
    }

    // 종목 시계열은 첫 봉부터 한 번 만들고 발표 기준일마다 그 인덱스의 점수를 뽑는다
    // 과거 미결제약정이 없어 맥스페인과 벽은 넣지 않고, 백필에는 iv30이 없어 IV 순위도 비운다
    private fun computeTaSymbol(
        context: RunContext,
        symbol: String,
        publications: List<Publication>,
        dayOf: (Publication) -> DayInputs,
    ) {
        val done = taScoreRepository.findPublicationIds(symbol, publications.map { it.publicationId!! }).toSet()
        val todo = publications.filter { it.publicationId !in done }
        if (todo.isEmpty()) return
        val series = taSeriesService.series(symbol, todo.last().sessionDate) ?: return
        val indexOf = series.bars.withIndex().associate { it.value.date to it.index }
        val todoIds = todo.map { it.publicationId!! }
        val pcr = tickerDailyMetricRepository.findBySymbolAndPublicationIdIn(symbol, todoIds)
            .associate { it.publicationId to it.pcrPercentile }

        val rows = mutableListOf<TaScore>()
        for (publication in todo) {
            // 그날 봉이 없으면 일일 발표처럼 점수를 만들지 않는다
            val index = indexOf[publication.sessionDate] ?: continue
            val id = publication.publicationId!!
            val day = dayOf(publication)
            val inputs = OutsideInputs(
                pcrPercentile = pcr[id],
                fearGreed = day.fearGreed,
                breadthPercent = day.breadth,
                macroEventAhead = day.events.isNotEmpty(),
            )
            val result = TaScoreCalculator.score(series, index, inputs)
            rows += TaScore.of(id, symbol, result, inputs, day.events, null)
        }
        jobRunner.inTransaction(context) { taScoreBatchRepository.insertAll(rows) }
        context.rowsWritten += rows.size
    }

    private fun computeSession(context: RunContext, base: LocalDate, calendar: SessionCalendar) {
        if (publicationRepository.existsBySessionDateAndStatus(base, PublicationStatus.BACKFILL)) return
        val target = calendar.next(base) ?: return
        val weekTarget = calendar.weekEnd(target) ?: return
        val tbill = macroDailyRepository.findFirstBySeriesAndObsDateLessThanEqualOrderByObsDateDesc(MacroSeries.TBILL_3M, base)
        val rate = if (tbill != null) tbill.value / 100 else null

        jobRunner.inTransaction(context) {
            val publication = publicationRepository.save(
                Publication(sessionDate = base, modelVersion = ModelVersions.BACKFILL, status = PublicationStatus.BACKFILL),
            )
            // 거래일 하나의 지표를 모아서 한 번에 넣는다
            val metrics = mutableListOf<TickerDailyMetric>()
            for (symbol in universeService.symbols()) {
                // 읽기만 한 엔티티가 거래일 내내 쌓이면 조회마다 자동 flush가 전부 다시 검사해서 종목이 갈수록 느려진다
                entityManager.clear()
                val metric = computeMetric(publication.publicationId!!, symbol, base, target, weekTarget, calendar, rate) ?: continue
                metrics += metric
                context.rowsWritten++
            }
            tickerDailyMetricBatchRepository.insertAll(metrics)
        }
    }

    private fun computeMetric(
        publicationId: Long,
        symbol: String,
        base: LocalDate,
        target: LocalDate,
        weekTarget: LocalDate,
        calendar: SessionCalendar,
        rate: Double?,
    ): TickerDailyMetric? {
        val stock = stockDailyRepository.findBySymbolAndSessionDate(symbol, base) ?: return null
        val spot = stock.closeRaw
        val daily = optionDailyRepository.findByUnderlyingAndSessionDateAndFeed(symbol, base, Feeds.OPRA)
        if (daily.isEmpty()) return null
        val expiries = daily.map { it.expirationDate }.toSet()
        val nearest = ExpiryPicker.nearest(expiries, base)
        val weekly = ExpiryPicker.weekly(expiries, base, target)
        val nearestRows = daily.filter { it.expirationDate == nearest }
        val weeklyRows = daily.filter { it.expirationDate == weekly }
        val dayIv = if (nearest != null) atmImpliedVol(nearestRows, spot, base, rate) else null
        val weekIv = if (weekly != null) atmImpliedVol(weeklyRows, spot, base, rate) else null

        val rows = daily.map { OptionRow(it.expirationDate, it.strike, it.optionType, volume = it.volume) }
        val pcr = PcrCalculator.volume(rows)
        val percentile = if (pcr != null) {
            val history = tickerDailyMetricRepository.findPcrHistory(symbol, base, PcrCalculator.HISTORY)
            PcrCalculator.percentile(pcr, history)
        } else {
            null
        }
        val closes = stockDailyRepository
            .findBySymbolAndSessionDateLessThanEqualOrderBySessionDateDesc(symbol, base, PageRequest.of(0, RV_ROWS))
            .map { it.closeAdj }
            .reversed()
        val stdev = RealizedVolCalculator.dailyStdev(closes)
        val dayDays = calendar.countBetween(base, target)
        val weekDays = calendar.countBetween(base, weekTarget)
        val dayWidth = if (dayIv != null) ExpectedMoveCalculator.width(spot, dayIv.iv, dayDays) else null
        val weekWidth = if (weekIv != null) ExpectedMoveCalculator.width(spot, weekIv.iv, weekDays) else null
        val dayRvWidth = if (stdev != null) RealizedVolCalculator.width(spot, stdev, dayDays) else null
        val weekRvWidth = if (stdev != null) RealizedVolCalculator.width(spot, stdev, weekDays) else null
        return TickerDailyMetric(
            publicationId = publicationId,
            symbol = symbol,
            baseSession = base,
            targetSession = target,
            weekTargetSession = weekTarget,
            baseClose = spot,
            dayIv = dayIv?.iv,
            dayIvExpiry = if (dayIv != null) nearest else null,
            dayIvFallback = dayIv?.fallback,
            dayWidth = dayWidth,
            weekIv = weekIv?.iv,
            weekIvExpiry = if (weekIv != null) weekly else null,
            weekIvFallback = weekIv?.fallback,
            weekWidth = weekWidth,
            dayRvWidth = dayRvWidth,
            weekRvWidth = weekRvWidth,
            pcrVolume = pcr,
            pcrPercentile = percentile,
        )
    }

    private fun atmImpliedVol(rows: List<OptionDaily>, spot: Double, base: LocalDate, rate: Double?): AtmIv? {
        if (rate == null) return null
        val strikes = rows.map { it.strike }
            .distinct()
            .sortedBy { abs(it - spot) }
            .take(NEAR_STRIKES)
            .toSet()
        val nearRows = rows.filter { it.strike in strikes }
        val inverted = nearRows.map { row ->
            val years = ChronoUnit.DAYS.between(base, row.expirationDate) / CALENDAR_DAYS
            val price = row.closePrice
            val iv = if (price != null) {
                BlackScholes.impliedVol(row.optionType, price, spot, row.strike, years, rate)
            } else {
                null
            }
            OptionRow(row.expirationDate, row.strike, row.optionType, iv = iv)
        }
        return ExpectedMoveCalculator.atmIv(inverted, spot)
    }

    private companion object {
        const val RV_ROWS = 21
        const val NEAR_STRIKES = 5
        const val CALENDAR_DAYS = 365.0
    }
}
