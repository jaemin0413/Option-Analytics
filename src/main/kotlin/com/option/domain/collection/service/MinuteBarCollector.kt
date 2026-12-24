package com.option.domain.collection.service

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.option.domain.collection.client.AlpacaClient
import com.option.domain.market.entity.MarketSession
import com.option.domain.market.repository.MarketSessionRepository
import com.option.domain.market.repository.MinuteBarJdbcRepository
import com.option.domain.market.repository.MinuteBarRow
import com.option.domain.market.service.TradingCalendarService
import com.option.domain.market.service.UniverseService
import com.option.domain.market.util.MarketTime
import com.option.domain.market.vo.Feeds
import com.option.global.properties.TradingProperties
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.concurrent.atomic.AtomicReference

data class MinuteBarCollectResult(
    val watermark: Instant?,
    val barsWritten: Int,
    // 마감 뒤 지연 봉 유예까지 지난 거래일. 아니면 null
    val closedSession: LocalDate?,
    // 이 시각까지의 주문은 만료해도 된다
    val expireCutoff: Instant?,
)

// 15분 지연 SIP 1분봉 수집
@Service
class MinuteBarCollector(
    private val alpacaClient: AlpacaClient,
    private val universeService: UniverseService,
    private val marketSessionRepository: MarketSessionRepository,
    private val tradingCalendarService: TradingCalendarService,
    private val minuteBarJdbcRepository: MinuteBarJdbcRepository,
    private val jobRunner: JobRunner,
    private val properties: TradingProperties,
    meterRegistry: MeterRegistry,
    private val clock: Clock,
    objectMapper: ObjectMapper,
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    // 기본 파싱은 가격을 Double로 읽는다. 본문을 BigDecimal로 다시 읽는다
    private val decimalReader = objectMapper.reader().with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
    // 게이지는 읽는 시점에 계산해야 수집이 멈춘 것이 보인다
    private val latestBarAt = meterRegistry.gauge("trading.minute_bar.delay.seconds", AtomicReference<Instant?>()) { latest ->
        latest.get()?.let { Duration.between(it, clock.instant()).seconds.toDouble() } ?: -1.0
    }!!
    private val invalidPrices = meterRegistry.counter("trading.minute_bar.invalid_price")

    fun collect(context: RunContext, extraSymbols: Collection<String> = emptyList()): MinuteBarCollectResult {
        val now = clock.instant().truncatedTo(ChronoUnit.MINUTES)
        val timing = properties.minuteBar
        val delayedEnd = now.minus(timing.delayMinutes, ChronoUnit.MINUTES)
        val settledThrough = now.minus(timing.settlementDelayMinutes, ChronoUnit.MINUTES)
        val sessions = marketSessionRepository.findAll().associateBy { it.sessionDate }
        val target = sessions.values.filter { !it.openAt.isAfter(delayedEnd) }.maxByOrNull { it.openAt }
            ?: return NOTHING
        // 정규장 마지막 1분봉은 마감 1분 전이다
        val lastBarAt = target.closeAt.minusSeconds(60)
        val end = minOf(delayedEnd, lastBarAt)
        val maxBarAt = minuteBarJdbcRepository.findMaxBarAt()
        if (maxBarAt != null) latestBarAt.set(maxBarAt)
        // 늦게 도착하는 봉과 보정값을 보완하기 위해 5분 겹쳐 받는다
        val start = if (maxBarAt == null) target.openAt else
            maxOf(maxBarAt.minus(timing.lateArrivalMinutes, ChronoUnit.MINUTES), retentionFloor(target.sessionDate))

        val symbols = (universeService.symbols() + extraSymbols).distinct()
        if (symbols.isEmpty()) return NOTHING
        // 묶음 실패는 그대로 올린다. 일부 종목만 저장하면 워터마크가 빠진 봉을 건너뛴다
        // shortcut: 전부 메모리에 모은다. 며칠 밀린 따라잡기가 힙을 넘기면 거래일 단위로 나눠 저장한다
        val bars = symbols.chunked(CHUNK).flatMap { fetch(context, it, start, end, sessions) }
        val written = jobRunner.inTransaction(context) { minuteBarJdbcRepository.upsertAll(bars) }

        context.rowsWritten += written
        context.symbolsOk += symbols.size
        val latest = listOfNotNull(maxBarAt, bars.maxOfOrNull { it.barAt }).maxOrNull()
        if (latest != null) latestBarAt.set(latest)

        // 요청 범위의 저장에 성공했고, 지연 봉 유예도 지난 시각까지만 정산한다
        val watermark = minOf(end, settledThrough)
        val expirableThrough = now.minus(timing.expiryDelayMinutes, ChronoUnit.MINUTES)
        val closed = !expirableThrough.isBefore(lastBarAt)
        val expireCutoff = sessions.values.asSequence()
            .map { it.closeAt.minusSeconds(60) }
            .filter { !it.isAfter(expirableThrough) }
            .maxOrNull()
        return MinuteBarCollectResult(watermark, written, target.sessionDate.takeIf { closed }, expireCutoff)
    }

    // referenceSession까지 보관 거래일 수만큼 남기고 지운다
    fun pruneOldBars(context: RunContext, referenceSession: LocalDate): Int {
        val cutoff = retentionFloor(referenceSession)
        return jobRunner.inTransaction(context) { minuteBarJdbcRepository.deleteBefore(cutoff) }
    }

    private fun retentionFloor(session: LocalDate): Instant {
        val calendar = tradingCalendarService.calendar()
        val oldest = generateSequence(session, calendar::prev).take(properties.minuteBar.retentionDays).last()
        return checkNotNull(tradingCalendarService.openAt(oldest)) { "거래일 정보가 없습니다: $oldest" }
    }

    private fun fetch(
        context: RunContext,
        symbols: List<String>,
        start: Instant,
        end: Instant,
        sessions: Map<LocalDate, MarketSession>,
    ): List<MinuteBarRow> {
        val bars = mutableListOf<MinuteBarRow>()
        val params = mapOf(
            "symbols" to symbols.joinToString(","),
            "timeframe" to "1Min",
            "start" to start.toString(),
            "end" to end.toString(),
            "feed" to Feeds.SIP,
            "adjustment" to "raw",
            "limit" to "10000",
        )
        alpacaClient.forEachPage(context, "minute_bars", "/v2/stocks/bars", params) { response, _, _ ->
            val json = decimalReader.readTree(response.body)
            check(json.path("bars").isObject) { "minute_bars 응답 형식 오류" }
            json.path("bars").fields().forEach { (symbol, list) ->
                for (bar in list) {
                    val barAt = Instant.parse(bar.path("t").asText())
                    // 장전·장후·휴장일 봉은 버린다
                    val session = sessions[barAt.atZone(MarketTime.ET).toLocalDate()] ?: continue
                    if (barAt.isBefore(session.openAt) || !barAt.isBefore(session.closeAt)) continue
                    // 없거나 숫자가 아닌 가격과 컬럼 범위 밖 가격은 묶음 전체의 저장을 실패시키므로 여기서 거른다
                    val open = price(bar.path("o"))
                    val close = price(bar.path("c"))
                    if (open == null || close == null) {
                        logger.warn("가격이 잘못된 분봉 제외 symbol={} barAt={}", symbol, barAt)
                        invalidPrices.increment()
                        continue
                    }
                    val parsedHigh = price(bar.path("h"))
                    val parsedLow = price(bar.path("l"))
                    val rawVolume = bar.path("v")
                    val high = maxOf(open, close, parsedHigh ?: open)
                    val low = minOf(open, close, parsedLow ?: open)
                    val highReported = parsedHigh == high
                    val lowReported = parsedLow == low
                    val volume = if (rawVolume.canConvertToLong()) rawVolume.longValue().coerceAtLeast(0) else 0L
                    if (!highReported || !lowReported || !rawVolume.canConvertToLong() || rawVolume.longValue() < 0) {
                        logger.warn("고가·저가·거래량을 보정한 분봉 symbol={} barAt={}", symbol, barAt)
                    }
                    bars += MinuteBarRow(symbol, barAt, open, high, low, close, volume, highReported, lowReported)
                }
            }
        }
        return bars
    }

    // 범위를 먼저 본다. 극단적인 지수는 setScale이 감당하지 못한다
    private fun price(node: JsonNode): BigDecimal? =
        if (node.isNumber && node.decimalValue() in PRICE_RANGE) node.decimalValue().setScale(6, RoundingMode.HALF_UP) else null

    private companion object {
        // minute_bar 가격 컬럼 NUMERIC(18,6)에 들어가는 범위
        val PRICE_RANGE = BigDecimal("0.000001")..BigDecimal("999999999999.999999")
        const val CHUNK = 100
        val NOTHING = MinuteBarCollectResult(null, 0, null, null)
    }
}
