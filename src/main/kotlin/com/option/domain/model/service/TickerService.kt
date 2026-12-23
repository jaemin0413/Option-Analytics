package com.option.domain.model.service

import com.option.domain.market.entity.OptionDaily
import com.option.domain.market.repository.InstrumentRepository
import com.option.domain.market.repository.OptionDailyRepository
import com.option.domain.market.service.TradingCalendarService
import com.option.domain.market.util.OccSymbol
import com.option.domain.market.vo.EtfNames
import com.option.domain.market.vo.Feeds
import com.option.domain.market.vo.OptionType
import com.option.domain.model.calculator.ta.TaRules
import com.option.domain.model.dto.response.BarResponse
import com.option.domain.model.dto.response.CategoryResponse
import com.option.domain.model.dto.response.ChartResponse
import com.option.domain.model.dto.response.CloudResponse
import com.option.domain.model.dto.response.IndicatorResponse
import com.option.domain.model.dto.response.JudgedResponse
import com.option.domain.model.dto.response.OptionsResponse
import com.option.domain.model.dto.response.PublicationResponse
import com.option.domain.model.dto.response.ScreenerItemResponse
import com.option.domain.model.dto.response.ScreenerResponse
import com.option.domain.model.dto.response.StoredResponse
import com.option.domain.model.dto.response.StrikeResponse
import com.option.domain.model.dto.response.SummaryResponse
import com.option.domain.model.dto.response.TickerDetailResponse
import com.option.domain.model.dto.response.TickerItemResponse
import com.option.domain.model.entity.Publication
import com.option.domain.model.entity.TaScore
import com.option.domain.model.entity.TickerDailyMetric
import com.option.domain.model.repository.PublicationRepository
import com.option.domain.model.repository.ScreenerQueryRepository
import com.option.domain.model.repository.TaHistoryQueryRepository
import com.option.domain.model.repository.TaScoreRepository
import com.option.domain.model.repository.TickerDailyMetricRepository
import com.option.domain.model.vo.PublicationStatus
import com.option.global.apiPayLoad.error.ModelErrorCode
import com.option.global.apiPayLoad.exception.BusinessException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.LocalDate
import kotlin.math.abs
import kotlin.math.max

// 종목 상세, 차트, 종목 목록, 종목 찾기. 모두 마지막 공개 발표 기준이다
@Service
@Transactional(readOnly = true)
class TickerService(
    private val publicationRepository: PublicationRepository,
    private val taScoreRepository: TaScoreRepository,
    private val tickerDailyMetricRepository: TickerDailyMetricRepository,
    private val taHistoryQueryRepository: TaHistoryQueryRepository,
    private val screenerQueryRepository: ScreenerQueryRepository,
    private val optionDailyRepository: OptionDailyRepository,
    private val instrumentRepository: InstrumentRepository,
    private val tradingCalendarService: TradingCalendarService,
    private val taSeriesService: TaSeriesService,
    private val clock: Clock,
) {
    // 종목 상세. 점수 행이 없는 종목은 M003
    fun getTicker(symbol: String): TickerDetailResponse {
        val publication = latest()
        val id = publication.publicationId!!
        val instrument = instrumentRepository.findBySymbol(symbol)
        val row = taScoreRepository.findByPublicationIdAndSymbol(id, symbol)
        if (instrument == null || row == null) throw BusinessException(ModelErrorCode.TICKER_NOT_FOUND, mapOf("symbol" to symbol))
        val metric = tickerDailyMetricRepository.findByPublicationIdAndSymbol(id, symbol)
        val indicators = TaRules.INDICATORS.map { indicator ->
            IndicatorResponse(indicator, row.values[indicator], row.extras[indicator], row.votes[indicator], indicator in TaRules.DISPLAY_ONLY)
        }
        return TickerDetailResponse(
            publication = PublicationResponse.of(publication, tradingCalendarService.calendar()),
            analysis = SummaryResponse.of(row, instrument, metric?.baseClose),
            indicators = indicators,
            options = options(symbol, publication.sessionDate, metric, row),
        )
    }

    // 차트. 입력은 첫 봉부터 마지막 공개 발표 기준일까지이고 응답만 최근 260봉으로 자른다
    fun getChart(symbol: String): ChartResponse {
        val publication = latest()
        val series = taSeriesService.series(symbol, publication.sessionDate)
            ?: throw BusinessException(ModelErrorCode.TICKER_NOT_FOUND, mapOf("symbol" to symbol))
        val size = series.bars.size
        val from = max(0, size - CHART_BARS)
        val bars = series.bars.subList(from, size)
        // 마지막 봉이 발표 기준일이 아니면 차트가 발표와 어긋난다
        if (bars.lastOrNull()?.date != publication.sessionDate) throw BusinessException(ModelErrorCode.TICKER_NOT_FOUND, mapOf("symbol" to symbol))

        val all = series.byName().mapValues { it.value.subList(from, size) }
        val macd = mapOf("line" to all["macdLine"], "signal" to all["macdSignal"], "histogram" to all["macdHistogram"])
        val lines = all.filterKeys { !it.startsWith("macd") } + mapOf("macd" to macd, "volumeMa" to series.volumeMa.subList(from, size))

        // 일목 미래 구름에 거래일 날짜를 붙인다. 달력이 모자라면 거기서 끊는다
        val calendar = tradingCalendarService.calendar()
        val future = mutableListOf<CloudResponse>()
        var day = bars.last().date
        for (k in series.futureSpanA.indices) {
            day = calendar.next(day) ?: break
            future += CloudResponse(day, series.futureSpanA[k], series.futureSpanB[k])
        }

        val stored = taHistoryQueryRepository.findStored(symbol, bars.first().date, bars.last().date).associateBy { it.session }
        val days = bars.map { stored[it.date] }
        return ChartResponse(
            bars = bars.map { BarResponse(it.date, it.open, it.high, it.low, it.close, it.volume?.toLong()) },
            lines = lines,
            ichimokuFuture = future,
            stored = StoredResponse(
                source = days.map { it?.source },
                grade = days.map { it?.grade },
                score = days.map { it?.score },
                pcrRank = days.map { it?.pcrRank },
                ivRank = days.map { it?.ivRank },
                sentiment = days.map { it?.sentiment },
                breadth = days.map { it?.breadth },
            ),
        )
    }

    // q가 없으면 마지막 공개 발표에 점수가 있는 종목 전체, 있으면 심볼 앞부분으로 20개
    fun getTickers(q: String?): List<TickerItemResponse> {
        if (!q.isNullOrBlank()) {
            return instrumentRepository.findTop20BySymbolStartingWithOrderBySymbol(q.trim().uppercase()).map(TickerItemResponse::from)
        }
        val symbols = taScoreRepository.findSymbols(latest().publicationId!!).toSet()
        return instrumentRepository.findAll()
            .filter { it.symbol in symbols }
            .sortedBy { it.symbol }
            .map(TickerItemResponse::from)
    }

    // 종목 찾기. 마지막 공개 발표의 전체 종목을 가격, 직전 발표 판단과 함께 준다
    fun getScreener(): ScreenerResponse {
        val publication = latest()
        val id = publication.publicationId!!
        val base = publication.sessionDate
        val prior = publicationRepository.findFirstBySessionDateLessThanAndStatusOrderBySessionDateDescPublicationIdDesc(base, PublicationStatus.PUBLISHED)
        val calendar = tradingCalendarService.calendar()
        val previousDay = calendar.prev(base)
        val closes = screenerQueryRepository.findRecentCloses(id, base, RECENT_CLOSES)
        val items = screenerQueryRepository.findRows(id, prior?.publicationId).map { row ->
            val bars = closes[row.symbol].orEmpty()
            // 기준일이나 직전 거래일 봉이 없으면 지난 등락이 오늘 값처럼 보이므로 등락률을 비운다
            val current = bars.lastOrNull()?.takeIf { it.date == base }?.close
            val previous = bars.getOrNull(bars.size - 2)?.takeIf { it.date == previousDay }?.close
            ScreenerItemResponse(
                symbol = row.symbol,
                name = EtfNames.displayName(row.symbol, row.name),
                group = row.group,
                grade = row.current.grade,
                score = row.current.score,
                split = row.split,
                close = row.close,
                changePercent = if (current == null || previous == null) null else (current - previous) / previous * 100,
                recentCloses = bars.map { it.close },
                categories = CategoryResponse.of(row.current.categories),
                prior = row.prior?.let { JudgedResponse(it.grade, it.score, CategoryResponse.of(it.categories)) },
            )
        }
        return ScreenerResponse(PublicationResponse.of(publication, calendar), prior?.sessionDate, items)
    }

    // 화면에 보이는 마지막 공개 발표. 없으면 M001
    private fun latest(): Publication =
        publicationRepository.findLatestVisible(clock.instant()) ?: throw BusinessException(ModelErrorCode.PUBLICATION_NOT_FOUND)

    // 그날 옵션 행이 하나도 없으면 null. 벽과 맥스페인은 그날 발표 값이고 IV는 퍼센트로 바꾼다
    private fun options(symbol: String, base: LocalDate, metric: TickerDailyMetric?, row: TaScore): OptionsResponse? {
        if (metric == null || !optionDailyRepository.existsByUnderlyingAndSessionDateAndFeed(symbol, base, Feeds.INDICATIVE)) return null
        val close = metric.baseClose
        val sigma = metric.weekWidth
        val iv30 = metric.iv30
        val iv60 = metric.iv60
        val skew30 = metric.skew30
        return OptionsResponse(
            put = metric.putWallStrike,
            pain = metric.maxpainStrike,
            call = metric.callWallStrike,
            gex = metric.gexWeekly,
            pcr = metric.pcrVolume,
            pcrRank = metric.pcrPercentile,
            oiPcr = metric.pcrOi,
            iv = if (iv30 == null) null else iv30 * 100,
            ivRank = row.values["iv"],
            skew = if (skew30 == null) null else skew30 * 100,
            term = if (iv30 == null || iv60 == null || iv60 == 0.0) null else iv30 / iv60,
            low = if (close != null && sigma != null) close - sigma else null,
            high = if (close != null && sigma != null) close + sigma else null,
            sigma = sigma,
            strikesExpiry = metric.maxpainExpiry,
            strikes = strikes(symbol, base, metric),
        )
    }

    // 행사가별 풋과 콜 미결제약정. 현재가 ±2σ 안의 행사가에 풋 벽, 콜 벽, 맥스페인 행사가를 늘 더한다
    // 행사가 내림차순으로 준다
    // 벽과 맥스페인을 낸 이번 주 만기 하나만 센다
    private fun strikes(symbol: String, base: LocalDate, metric: TickerDailyMetric): List<StrikeResponse> {
        val expiry = metric.maxpainExpiry ?: return emptyList()
        val rows = weeklyRows(symbol, base, expiry)
        // 발표 계산처럼 오늘 미결제약정이 하나도 없으면 오늘 계약을 두고 가장 최근 세션의 같은 계약 값을 채운다
        var fallback = emptyMap<String, Long?>()
        if (rows.none { it.openInterest != null }) {
            val session = optionDailyRepository.findLatestOiSessionBefore(symbol, Feeds.INDICATIVE, base)
            if (session != null) fallback = weeklyRows(symbol, session, expiry).associate { it.contractSymbol to it.openInterest }
        }
        val close = metric.baseClose
        val sigma = metric.weekWidth
        val pinned = setOfNotNull(metric.putWallStrike, metric.callWallStrike, metric.maxpainStrike)
        val result = mutableListOf<StrikeResponse>()
        for ((strike, contracts) in rows.groupBy { it.strike }) {
            val near = close != null && sigma != null && abs(strike - close) <= 2 * sigma
            if (!near && strike !in pinned) continue
            result += StrikeResponse(strike, openInterest(contracts, OptionType.PUT, fallback), openInterest(contracts, OptionType.CALL, fallback))
        }
        return result.sortedByDescending { it.strike }
    }

    // 주간 만기 한 개의 표준 계약만
    private fun weeklyRows(symbol: String, session: LocalDate, expiry: LocalDate): List<OptionDaily> =
        optionDailyRepository.findByUnderlyingAndSessionDateAndFeedAndExpirationDate(symbol, session, Feeds.INDICATIVE, expiry)
            .filter { OccSymbol.parse(it.contractSymbol)?.isStandardFor(symbol) == true }

    // 같은 행사가의 풋이나 콜 미결제약정 합
    private fun openInterest(contracts: List<OptionDaily>, type: OptionType, fallback: Map<String, Long?>): Long =
        contracts.filter { it.optionType == type }.sumOf { it.openInterest ?: fallback[it.contractSymbol] ?: 0L }

    private companion object {
        // 1Y 버튼 분량
        const val CHART_BARS = 260

        // 종목 찾기 스파크라인 분량
        const val RECENT_CLOSES = 20
    }
}
