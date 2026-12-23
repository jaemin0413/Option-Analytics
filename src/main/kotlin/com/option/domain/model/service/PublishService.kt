package com.option.domain.model.service

import com.option.domain.collection.service.JobRunner
import com.option.domain.collection.service.RunContext
import com.option.domain.market.entity.EventCalendar
import com.option.domain.market.entity.MacroDaily
import com.option.domain.market.entity.OptionDaily
import com.option.domain.market.entity.StockDaily
import com.option.domain.market.repository.EventCalendarRepository
import com.option.domain.market.repository.MacroDailyRepository
import com.option.domain.market.repository.OptionDailyRepository
import com.option.domain.market.repository.StockDailyRepository
import com.option.domain.market.service.TradingCalendarService
import com.option.domain.market.service.UniverseService
import com.option.domain.market.util.MarketTime
import com.option.domain.market.util.OccSymbol
import com.option.domain.market.util.SessionCalendar
import com.option.domain.market.vo.EventType
import com.option.domain.market.vo.Feeds
import com.option.domain.market.vo.MacroSeries
import com.option.domain.market.vo.SymbolGroup
import com.option.domain.model.calculator.AtmIv
import com.option.domain.model.calculator.Breadth
import com.option.domain.model.calculator.ExpectedMoveCalculator
import com.option.domain.model.calculator.ExpiryPicker
import com.option.domain.model.calculator.GexCalculator
import com.option.domain.model.calculator.MaxPainCalculator
import com.option.domain.model.calculator.OptionIvCalculator
import com.option.domain.model.calculator.OptionRow
import com.option.domain.model.calculator.PcrCalculator
import com.option.domain.model.calculator.RealizedVolCalculator
import com.option.domain.model.calculator.RiskCalculator
import com.option.domain.model.calculator.RiskInput
import com.option.domain.model.calculator.ta.OutsideInputs
import com.option.domain.model.calculator.ta.TaScoreCalculator
import com.option.domain.model.entity.MarketRisk
import com.option.domain.model.entity.Publication
import com.option.domain.model.entity.TaScore
import com.option.domain.model.entity.TickerDailyMetric
import com.option.domain.model.repository.MarketRiskRepository
import com.option.domain.model.repository.PublicationRepository
import com.option.domain.model.repository.TaScoreBatchRepository
import com.option.domain.model.repository.TaScoreRepository
import com.option.domain.model.repository.TickerDailyMetricRepository
import com.option.domain.model.vo.GexDetail
import com.option.domain.model.vo.ModelVersions
import com.option.domain.model.vo.PublicationStatus
import com.option.domain.model.vo.RiskIndicator
import com.option.global.apiPayLoad.error.ModelErrorCode
import com.option.global.apiPayLoad.exception.BusinessException
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.LoggerFactory
import org.springframework.data.domain.PageRequest
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

// 발표 작업
@Service
class PublishService(
    private val publicationRepository: PublicationRepository,
    private val tickerDailyMetricRepository: TickerDailyMetricRepository,
    private val taScoreRepository: TaScoreRepository,
    private val taScoreBatchRepository: TaScoreBatchRepository,
    private val marketRiskRepository: MarketRiskRepository,
    private val optionDailyRepository: OptionDailyRepository,
    private val stockDailyRepository: StockDailyRepository,
    private val macroDailyRepository: MacroDailyRepository,
    private val eventCalendarRepository: EventCalendarRepository,
    private val tradingCalendarService: TradingCalendarService,
    private val universeService: UniverseService,
    private val taSeriesService: TaSeriesService,
    private val jobRunner: JobRunner,
    private val transactionTemplate: TransactionTemplate,
    private val clock: Clock,
    meterRegistry: MeterRegistry,
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    // 마지막 발표가 21시 마감보다 몇 초 늦었는지. 음수면 마감 전에 준비가 끝났다는 뜻이다.
    private val publishDelay = meterRegistry.gauge("option.publish.delay.seconds", AtomicLong(0))!!

    // 옵션 지표, 기술적 분석 점수, 위험도 계산
    fun compute(context: RunContext) {
        val base = context.session
        val calendar = tradingCalendarService.calendar()
        val target = calendar.next(base) ?: throw BusinessException(ModelErrorCode.CALENDAR_SESSION_MISSING)
        val weekTarget = calendar.weekEnd(target) ?: throw BusinessException(ModelErrorCode.CALENDAR_SESSION_MISSING)
        val window = TaScoreCalculator.eventWindow(calendar, base)

        val publication = publicationRepository.save(Publication(sessionDate = base, modelVersion = ModelVersions.LIVE, status = PublicationStatus.COMPUTING))
        val publicationId = publication.publicationId!!

        val symbols = universeService.symbols()
        context.symbolsTotal = symbols.size
        // 점수 일정 창의 끝이 주 목표일과 같거나 늦어서 예상 범위 일정까지 한 번에 읽는다
        val events = eventCalendarRepository.findByEventDateBetweenOrderByEventDate(base.plusDays(1), window.last())
        // 시장 입력과 직전 발표 조회는 부가 작업이다. 실패하면 부가 실패로 세고 빈 입력으로 계산한다
        var breadth = Breadth(null, 0, 0)
        var fearGreed: Double? = null
        var prior: PriorPublication? = null
        jobRunner.auxiliary(context, "MARKET_BREADTH") { breadth = taSeriesService.breadth(base, calendar) }
        jobRunner.auxiliary(context, "MARKET_FEAR_GREED") { fearGreed = taSeriesService.fearGreed(base) }
        jobRunner.auxiliary(context, "PRIOR_PUBLICATION") { prior = priorPublication(base, symbols) }
        // 폭 카드가 발표 뒤에 다시 세지 않도록 센 수를 발표에 남긴다
        if (breadth.percentAboveSma50 != null) {
            publication.breadthAbove = breadth.above
            publication.breadthCounted = breadth.counted
        }
        val market = MarketInputs(fearGreed, breadth.percentAboveSma50)
        symbols.forEach { symbol ->
            jobRunner.isolated(context, symbol) {
                val input = SymbolInput(symbol, publicationId, base, target, weekTarget, calendar)
                val symbolEvents = events.filter { it.symbol == "" || it.symbol == symbol }
                val result = computeSymbol(input, symbolEvents, window, market, prior)
                jobRunner.inTransaction(context) {
                    tickerDailyMetricRepository.save(result.metric)
                    if (result.score != null) taScoreBatchRepository.insertAll(listOf(result.score))
                }
                context.rowsWritten++
                // 계산 입력 부족은 실패가 아니라 따로 센다. 이전 OI 사용은 당일 OI 성공이 아니다
                if (result.metric.baseClose == null) context.count("compute.no_stock_bar")
                if (result.priorOi) context.count("compute.prior_oi")
                if (result.score == null) context.count("compute.no_ta")
            }
        }

        // 위험도는 부가 작업이라 실패해도 종목 계산의 성패를 바꾸지 않는다
        jobRunner.auxiliary(context, "RISK") {
            val risk = buildRisk(publicationId, base)
            jobRunner.inTransaction(context) { marketRiskRepository.save(risk) }
        }
        // 종목이 하나도 성공하지 못했으면 COMPUTING으로 두어 발표 대상이 되지 않게 한다. 예외로 덮지 않아 종목별 오류와 FAILED 판정이 그대로 남는다
        if (symbols.isNotEmpty() && context.symbolsOk == 0) {
            logger.warn("session={} 성공한 종목이 없어 COMPUTED로 올리지 않음 failed={}", base, context.symbolsFailed)
            return
        }
        publication.status = PublicationStatus.COMPUTED
        publicationRepository.save(publication)
    }

    // 21시에 발표
    fun publish(session: LocalDate) {
        val now = clock.instant()
        val slot = slotOf(session)
        transactionTemplate.executeWithoutResult {
            if (publicationRepository.existsBySessionDateAndStatus(session, PublicationStatus.PUBLISHED)) {
                throw BusinessException(ModelErrorCode.ALREADY_PUBLISHED, mapOf("session" to session))
            }
            val publication = publicationRepository
                .findFirstBySessionDateAndStatusOrderByPublicationIdDesc(session, PublicationStatus.COMPUTED)
                ?: throw BusinessException(ModelErrorCode.PUBLICATION_NOT_FOUND, mapOf("session" to session))

            if (marketRiskRepository.findByPublicationId(publication.publicationId!!) == null) {
                logger.warn("session={} 위험도 행 없이 공개", session)
            }

            // TA 행 수가 대상 종목 수보다 적어도 지금처럼 공개하고 모자란 수만 남긴다
            val expected = universeService.symbols().size.toLong()
            val written = taScoreRepository.countByPublicationId(publication.publicationId)
            if (written < expected) {
                logger.warn("session={} TA 점수 {}개 모자람 written={} expected={}", session, expected - written, written, expected)
            }

            publication.status = PublicationStatus.PUBLISHED
            publication.publishedAt = if (slot != null && now.isBefore(slot)) slot else now
        }
        if (slot != null) publishDelay.set(Duration.between(slot, now).seconds)
    }

    // 다음 거래일 21시 KST
    private fun slotOf(session: LocalDate): Instant? {
        val day = tradingCalendarService.calendar().next(session) ?: return null
        return day.atTime(PUBLISH_TIME).atZone(MarketTime.KST).toInstant()
    }

    private data class SymbolInput(
        val symbol: String,
        val publicationId: Long,
        val base: LocalDate,
        val target: LocalDate,
        val weekTarget: LocalDate,
        val calendar: SessionCalendar,
    )

    // 종목마다 같은 시장 전체 입력
    private data class MarketInputs(val fearGreed: Double?, val breadth: Double?)

    // 벽 투표가 쓰는 직전 공개 발표의 지표와 그날 봉
    private data class PriorPublication(
        val publicationId: Long,
        val metrics: Map<String, TickerDailyMetric>,
        val bars: Map<String, StockDaily>,
    )

    private data class Walls(val publicationId: Long, val put: Double, val call: Double)

    private data class SymbolResult(val metric: TickerDailyMetric, val score: TaScore?, val priorOi: Boolean = false)

    // 종목 하나의 옵션 지표와 기술적 분석 점수. 기준일 봉이 없으면 빈 지표만 남기고 점수는 만들지 않는다
    private fun computeSymbol(
        input: SymbolInput,
        events: List<EventCalendar>,
        window: List<LocalDate>,
        market: MarketInputs,
        prior: PriorPublication?,
    ): SymbolResult {
        val (symbol, publicationId, base, target, weekTarget, _) = input
        val stock = stockDailyRepository.findBySymbolAndSessionDate(symbol, base)
        if (stock == null) {
            val empty = TickerDailyMetric(publicationId = publicationId, symbol = symbol, baseSession = base, targetSession = target, weekTargetSession = weekTarget)
            return SymbolResult(empty, null)
        }

        val dbRows = optionDailyRepository.findByUnderlyingAndSessionDateAndFeed(symbol, base, Feeds.INDICATIVE)
            .filter { OccSymbol.parse(it.contractSymbol)?.isStandardFor(symbol) == true }
        // 현재 계약이 있고 OI가 하나도 없을 때만, 현재 계약과 일치하는 이전 OI만 쓴다
        val fallbackOi = if (dbRows.isNotEmpty() && dbRows.none { it.openInterest != null }) {
            val current = dbRows.map { it.contractSymbol }.toSet()
            previousOi(symbol, base).filterKeys { it in current }
        } else {
            emptyMap()
        }
        val rows = dbRows.map { toOptionRow(it, base, fallbackOi) }
        val oiDates = dbRows.mapNotNull { it.oiAsOfDate } +
            fallbackOi.values.map { it.second }
        val oiAsOf = oiDates.maxOrNull()

        val metric = buildMetric(input, stock.closeRaw, rows, oiAsOf, events.map { it.eventDate })
        val score = buildScore(input, stock, metric, events, window, market, prior)
        return SymbolResult(metric, score, fallbackOi.isNotEmpty())
    }

    private fun toOptionRow(
        row: OptionDaily,
        base: LocalDate,
        fallbackOi: Map<String, Pair<Long, LocalDate>>,
    ): OptionRow {
        val oi = row.openInterest ?: fallbackOi[row.contractSymbol]?.first
        return OptionRow(
            expiry = row.expirationDate,
            strike = row.strike,
            type = row.optionType,
            iv = row.impliedVol,
            delta = row.delta,
            gamma = row.gamma,
            oi = oi,
            volume = if (row.barDate == base) row.volume else null,
            close = row.closePrice,
        )
    }

    // 최근 미결제약정 사용
    private fun previousOi(symbol: String, base: LocalDate): Map<String, Pair<Long, LocalDate>> {
        val session = optionDailyRepository.findLatestOiSessionBefore(symbol, Feeds.INDICATIVE, base) ?: return emptyMap()
        return optionDailyRepository.findByUnderlyingAndSessionDateAndFeed(symbol, session, Feeds.INDICATIVE)
            .mapNotNull { row ->
                val oi = row.openInterest ?: return@mapNotNull null
                val date = row.oiAsOfDate ?: return@mapNotNull null
                row.contractSymbol to (oi to date)
            }
            .toMap()
    }

    private fun buildMetric(
        input: SymbolInput,
        spot: Double,
        rows: List<OptionRow>,
        oiAsOf: LocalDate?,
        eventDates: List<LocalDate>,
    ): TickerDailyMetric {
        val (symbol, publicationId, base, target, weekTarget, calendar) = input
        val expiries = rows.map { it.expiry }.toSet()
        val byExpiry = rows.groupBy { it.expiry }

        val nearest = ExpiryPicker.nearest(expiries, base)
        val weekly = ExpiryPicker.weekly(expiries, base, target)
        val monthly = ExpiryPicker.monthly(expiries, base)
        val dayDays = calendar.countBetween(base, target)
        val weekDays = calendar.countBetween(base, weekTarget)

        val dayIv: AtmIv? = if (nearest != null) ExpectedMoveCalculator.atmIv(byExpiry[nearest].orEmpty(), spot) else null
        val weekIv: AtmIv? = if (weekly != null) ExpectedMoveCalculator.atmIv(byExpiry[weekly].orEmpty(), spot) else null
        val iv = OptionIvCalculator.summarize(rows, spot, base)

        val closes = stockDailyRepository
            .findBySymbolAndSessionDateLessThanEqualOrderBySessionDateDesc(input.symbol, base, PageRequest.of(0, RV_ROWS))
            .map { it.closeAdj }
            .reversed()
        val stdev = RealizedVolCalculator.dailyStdev(closes)

        val weeklyRows = if (weekly != null) byExpiry[weekly].orEmpty() else emptyList()
        val monthlyRows = if (monthly != null) byExpiry[monthly].orEmpty() else emptyList()
        val concentration = MaxPainCalculator.compute(weeklyRows, spot)
        val monthlyConcentration = MaxPainCalculator.compute(monthlyRows, spot)
        val maxPainOk = weeklyRows.count { (it.oi ?: 0L) > 0 } >= MIN_MAXPAIN_CONTRACTS

        val gexWeekly = if (weekly != null) GexCalculator.compute(rows, spot, base, weekly) else null
        val gexMonthly = if (monthly != null) GexCalculator.compute(rows, spot, base, monthly) else null
        val gexAll = GexCalculator.compute(rows, spot, base, null)

        val weekRows = rows.filter { it.expiry.isAfter(base) && weekly != null && !it.expiry.isAfter(weekly) }
        val pcrVolume = PcrCalculator.volume(rows)
        val history = tickerDailyMetricRepository.findPcrHistory(symbol, base, PcrCalculator.HISTORY)
        val percentile = if (pcrVolume != null) PcrCalculator.percentile(pcrVolume, history) else null

        val oiDelayDays = if (oiAsOf != null) calendar.countBetween(oiAsOf, base) else null
        val dayWidth = if (dayIv != null) ExpectedMoveCalculator.width(spot, dayIv.iv, dayDays) else null
        val weekWidth = if (weekIv != null) ExpectedMoveCalculator.width(spot, weekIv.iv, weekDays) else null
        val dayRvWidth = if (stdev != null) RealizedVolCalculator.width(spot, stdev, dayDays) else null
        val weekRvWidth = if (stdev != null) RealizedVolCalculator.width(spot, stdev, weekDays) else null
        val gexDetail = if (gexWeekly != null) {
            GexDetail(
                byStrike = gexWeekly.byStrike.mapKeys { it.key.toString() },
                byExpiry = gexWeekly.byExpiry.mapKeys { it.key.toString() },
                callOiMissingRate = gexWeekly.callOiMissingRate,
                putOiMissingRate = gexWeekly.putOiMissingRate,
            )
        } else {
            null
        }

        return TickerDailyMetric(
            publicationId = publicationId,
            symbol = symbol,
            baseSession = base,
            targetSession = target,
            weekTargetSession = weekTarget,
            baseClose = spot,
            oiAsOfDate = oiAsOf,
            oiDelayDays = oiDelayDays,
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
            maxpainExpiry = weekly,
            maxpainStrike = if (maxPainOk) concentration.maxPain else null,
            maxpainNearestStrike = weeklyRows.map { it.strike }.minByOrNull { abs(it - spot) },
            callWallStrike = concentration.callWall,
            putWallStrike = concentration.putWall,
            monthlyExpiry = monthly,
            monthlyMaxpainStrike = monthlyConcentration.maxPain,
            monthlyCallWallStrike = monthlyConcentration.callWall,
            monthlyPutWallStrike = monthlyConcentration.putWall,
            gexWeekly = gexWeekly?.total,
            gexMonthly = gexMonthly?.total,
            gexAll = gexAll.total,
            gexContracts = gexWeekly?.contracts,
            gexContractMissingRate = gexWeekly?.contractMissingRate,
            gexOiMissingRate = gexWeekly?.oiMissingRate,
            gexAtmMissing = gexWeekly?.atmMissing,
            gexOfficial = gexWeekly?.official == true,
            gexDetail = gexDetail,
            pcrVolume = pcrVolume,
            pcrOi = PcrCalculator.openInterest(rows),
            pcrVolumeWeek = PcrCalculator.volume(weekRows),
            pcrOiWeek = PcrCalculator.openInterest(weekRows),
            pcrPercentile = percentile,
            iv30 = iv.iv30,
            iv60 = iv.iv60,
            skew30 = iv.skew30,
            skewPercentile = skewPercentile(symbol, base, iv.skew30),
            dayEvent = eventDates.any { it.isAfter(base) && !it.isAfter(target) },
            weekEvent = eventDates.any { it.isAfter(base) && !it.isAfter(weekTarget) },
        )
    }

    // 첫 봉부터 기준일까지 시계열을 만들고 마지막 봉인 기준일 점수를 낸다
    private fun buildScore(
        input: SymbolInput,
        stock: StockDaily,
        metric: TickerDailyMetric,
        events: List<EventCalendar>,
        window: List<LocalDate>,
        market: MarketInputs,
        prior: PriorPublication?,
    ): TaScore? {
        val series = taSeriesService.series(input.symbol, input.base) ?: return null
        val types = scoreEvents(input.symbol, events, window)
        val walls = wallsOf(metric, stock, prior)
        val gexWeekly = metric.gexWeekly
        // 시리즈는 수정 종가라서 원시 종가에서 나온 가격 입력도 같은 비율로 맞춘다
        val ratio = stock.closeAdj / stock.closeRaw
        fun adj(price: Double?) = if (price == null) null else price * ratio
        val inputs = OutsideInputs(
            maxPain = adj(metric.maxpainStrike),
            weeklySigma = adj(metric.weekWidth),
            putWall = adj(walls?.put),
            callWall = adj(walls?.call),
            // 품질이 공식이 아닌 날은 양수가 아니라고 넘겨 받침과 천장 표만 끄고 돌파는 본다
            gexPositive = metric.gexOfficial && gexWeekly != null && gexWeekly > 0,
            pcrPercentile = metric.pcrPercentile,
            ivRank = ivRank(input.symbol, input.base, metric.iv30),
            fearGreed = market.fearGreed,
            breadthPercent = market.breadth,
            macroEventAhead = types.any { it != EventType.EARNINGS },
            earningsAhead = EventType.EARNINGS in types,
        )
        val result = TaScoreCalculator.score(series, series.bars.lastIndex, inputs)
        return TaScore.of(input.publicationId, input.symbol, result, inputs, types, walls?.publicationId)
    }

    // 기준일 다음 거래일부터 5거래일 안의 거시 일정과 그 종목 실적. 엔진 입력과 저장할 일정 종류를 이 목록 하나로 만든다
    private fun scoreEvents(symbol: String, events: List<EventCalendar>, window: List<LocalDate>): List<EventType> {
        val stock = universeService.groupOf(symbol) == SymbolGroup.STOCK
        return events
            .filter { it.eventDate in window }
            .filter { it.eventType != EventType.EARNINGS || stock }
            .map { it.eventType }
            .distinct()
    }

    // 오늘 skew30이 직전 252개 발표의 skew30 중 몇 백분위인지. 스큐 실험 투표에 쓰고 계산은 IV 순위와 같다
    private fun skewPercentile(symbol: String, base: LocalDate, skew30: Double?): Double? {
        if (skew30 == null) return null
        val history = tickerDailyMetricRepository.findSkew30History(symbol, base, PcrCalculator.HISTORY)
        return PcrCalculator.percentile(skew30, history)
    }

    // 오늘 iv30이 직전 252개 발표의 iv30 중 몇 백분위인지. PCR 백분위와 같은 계산이고 이력이 모자라면 null
    private fun ivRank(symbol: String, base: LocalDate, iv30: Double?): Double? {
        if (iv30 == null) return null
        val history = tickerDailyMetricRepository.findIv30History(symbol, base, PcrCalculator.HISTORY)
        return PcrCalculator.percentile(iv30, history)
    }

    // 마지막 공개 발표의 지표와 그날 봉. 바로 전 거래일 발표가 아니어도 된다
    private fun priorPublication(base: LocalDate, symbols: List<String>): PriorPublication? {
        val prior = publicationRepository
            .findFirstBySessionDateLessThanAndStatusOrderBySessionDateDescPublicationIdDesc(base, PublicationStatus.PUBLISHED)
            ?: return null
        val id = prior.publicationId!!
        val metrics = tickerDailyMetricRepository.findByPublicationIdAndSymbolIn(id, symbols).associateBy { it.symbol }
        val bars = stockDailyRepository
            .findBySymbolInAndSessionDateBetween(symbols, prior.sessionDate, prior.sessionDate)
            .associateBy { it.symbol }
        return PriorPublication(id, metrics, bars)
    }

    // 직전 발표의 벽. 주간 만기가 바뀌었거나 분할일이면 가격 단위가 달라 결측이다
    private fun wallsOf(today: TickerDailyMetric, stock: StockDaily, prior: PriorPublication?): Walls? {
        if (prior == null) return null
        val metric = prior.metrics[today.symbol] ?: return null
        val put = metric.putWallStrike ?: return null
        val call = metric.callWallStrike ?: return null
        // 그날 봉이 없으면 분할인지 알 수 없어 결측으로 둔다
        val priorBar = prior.bars[today.symbol] ?: return null
        val todayRatio = stock.closeAdj / stock.closeRaw
        val priorRatio = priorBar.closeAdj / priorBar.closeRaw
        if (!sameWallUnit(today.maxpainExpiry, metric.maxpainExpiry, todayRatio, priorRatio)) return null
        return Walls(prior.publicationId, put, call)
    }

    // 발표마다 위험도 한 행. 시리즈마다 기준일 이하 마지막 관측값을 쓰고, 퍼센트로 오는 스프레드는 bp로 바꾼다
    private fun buildRisk(publicationId: Long, base: LocalDate): MarketRisk {
        val vix = latest(MacroSeries.VIX, base)
        val hy = latest(MacroSeries.HY_SPREAD, base)
        val hyHistory = macroDailyRepository.findBySeriesOrderByObsDate(MacroSeries.HY_SPREAD)
            .map { it.obsDate to it.value * BP }
        val hyChange = RiskCalculator.hyChange(hyHistory, base)
        val (vixId, termId, vvixId, hyLevelId, hyChangeId) = RiskCalculator.SCORED_IDS
        val scored = listOf(
            indicator(vixId, vix),
            ratio(termId, MacroSeries.VIX, MacroSeries.VIX_3M, base),
            indicator(vvixId, latest(MacroSeries.VVIX, base)),
            indicator(hyLevelId, hy, BP),
            RiskIndicator(hyChangeId, hyChange, null, if (hyChange == null) null else hy?.obsDate),
        )
        val values = scored.associate { it.id to it.value }
        val result = RiskCalculator.calculate(
            RiskInput(values[vixId], values[termId], values[vvixId], values[hyLevelId], values[hyChangeId]),
        )
        // id로 짝을 지어서 REFERENCE_IDS 순서가 바뀌어도 값이 맞는다
        val byId = listOf(
            indicator("ccc", latest(MacroSeries.CCC_SPREAD, base), BP),
            indicator("ig", latest(MacroSeries.IG_SPREAD, base), BP),
            indicator("skew", latest(MacroSeries.SKEW, base)),
            ratio("vix9d", MacroSeries.VIX_9D, MacroSeries.VIX, base),
            indicator("t10y3m", latest(MacroSeries.T10Y3M, base)),
            indicator("t10y2y", latest(MacroSeries.T10Y2Y, base)),
            indicator("nfci", latest(MacroSeries.NFCI, base)),
            indicator("stlfsi", latest(MacroSeries.STLFSI, base)),
            indicator("dollar", latest(MacroSeries.DOLLAR, base)),
            indicator("pcr", latest(MacroSeries.CBOE_TOTAL_PCR, base)),
        ).associateBy { it.id }
        val reference = inOrder(RiskCalculator.REFERENCE_IDS, byId)
        return MarketRisk(
            publicationId = publicationId,
            score = result.score,
            level = result.level,
            volatility = result.volatility,
            credit = result.credit,
            version = result.version,
            indicators = scored.map { it.copy(stage = result.stages[it.id]) },
            reference = reference,
        )
    }

    private fun latest(series: String, base: LocalDate): MacroDaily? =
        macroDailyRepository.findFirstBySeriesAndObsDateLessThanEqualOrderByObsDateDesc(series, base)

    // 점수에 넣는 지표의 단계는 계산한 뒤에 붙인다
    private fun indicator(id: String, row: MacroDaily?, scale: Double = 1.0): RiskIndicator =
        RiskIndicator(id, row?.value?.times(scale), null, row?.obsDate)

    // 두 시리즈가 모두 있는 가장 최근 같은 날짜끼리 나누고 그 날짜를 기준일로 붙인다
    private fun ratio(id: String, top: String, bottom: String, base: LocalDate): RiskIndicator {
        val result = RiskCalculator.ratio(history(top), history(bottom), base) ?: return RiskIndicator(id, null, null, null)
        return RiskIndicator(id, result.second, null, result.first)
    }

    private fun history(series: String): List<Pair<LocalDate, Double>> =
        macroDailyRepository.findBySeriesOrderByObsDate(series).map { it.obsDate to it.value }

    companion object {
        // 지표를 id 목록의 순서대로 늘어놓는다. 목록에 없는 id가 있으면 바로 실패한다
        internal fun inOrder(ids: List<String>, byId: Map<String, RiskIndicator>): List<RiskIndicator> = ids.map { byId.getValue(it) }

        // 기준일 다음 거래일 이 시각에 KST로 발표한다. 오늘 시장 응답의 다음 발표 시각도 이 값으로 낸다
        val PUBLISH_TIME: LocalTime = LocalTime.of(21, 0)

        private const val RV_ROWS = 21
        private const val MIN_MAXPAIN_CONTRACTS = 20
        private const val BP = 100.0

        // close_adj/close_raw가 이만큼 넘게 바뀐 날을 분할일로 본다
        private const val SPLIT_CHANGE = 0.05

        // 직전 발표 벽을 오늘 가격에 대 봐도 되는지. 주간 만기가 같고 분할일이 아니어야 한다
        fun sameWallUnit(todayExpiry: LocalDate?, priorExpiry: LocalDate?, todayRatio: Double, priorRatio: Double): Boolean {
            if (todayExpiry == null || todayExpiry != priorExpiry) return false
            return abs(todayRatio / priorRatio - 1) <= SPLIT_CHANGE
        }
    }
}
