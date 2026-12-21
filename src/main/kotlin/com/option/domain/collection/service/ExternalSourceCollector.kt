package com.option.domain.collection.service

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.option.domain.collection.client.PublicDataClient
import com.option.domain.collection.client.RawResponse
import com.option.domain.collection.repository.RawFileRepository
import com.option.domain.collection.vo.causeChain
import com.option.domain.market.entity.EventCalendar
import com.option.domain.market.entity.MacroDaily
import com.option.domain.market.repository.EventCalendarRepository
import com.option.domain.market.repository.MacroDailyRepository
import com.option.domain.market.service.TradingCalendarService
import com.option.domain.market.service.UniverseService
import com.option.domain.market.vo.EventType
import com.option.domain.market.vo.MacroSeries
import com.option.domain.market.util.SessionCalendar
import com.option.global.apiPayLoad.error.CollectionErrorCode
import com.option.global.apiPayLoad.exception.BusinessException
import com.option.global.properties.CnnProperties
import com.option.global.properties.FinnhubProperties
import com.option.global.properties.FredProperties
import com.option.global.properties.PublicSourceProperties
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.io.ByteArrayInputStream
import java.time.LocalDate
import java.time.YearMonth
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.concurrent.CancellationException

// 외부 소스
@Service
class ExternalSourceCollector(
    private val publicDataClient: PublicDataClient,
    private val rawFileStore: RawFileStore,
    private val rawFileRepository: RawFileRepository,
    private val macroDailyRepository: MacroDailyRepository,
    private val eventCalendarRepository: EventCalendarRepository,
    private val universeService: UniverseService,
    private val tradingCalendarService: TradingCalendarService,
    private val finnhubProperties: FinnhubProperties,
    private val fredProperties: FredProperties,
    private val cnnProperties: CnnProperties,
    private val publicSourceProperties: PublicSourceProperties,
    private val objectMapper: ObjectMapper,
    private val jobRunner: JobRunner,
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    // 외부 소스를 순서대로 받기
    fun collect(context: RunContext, today: LocalDate) {
        syncInstruments(context, today)
        collectFred(context, today.minusDays(FRED_DAILY_LOOKBACK_DAYS))
        jobRunner.auxiliary(context, "CBOE:PCR") { collectCboePcr(context, context.session) }
        listOf(MacroSeries.VVIX, MacroSeries.SKEW, MacroSeries.VIX_9D).forEach { name ->
            jobRunner.auxiliary(context, "CBOE:$name") { collectCboeHistory(context, name) }
        }
        jobRunner.auxiliary(context, "CNN:FEAR_GREED") { collectCnn(context, today) }
        jobRunner.auxiliary(context, "FED:FOMC") { collectFomc(context, today) }
        collectFredReleases(context, today)
        collectEarnings(context, today)
    }

    // 종목 양식에 맞추기
    fun syncInstruments(context: RunContext, today: LocalDate) {
        jobRunner.auxiliary(context, "SPDR:SPY") {
            val response = publicDataClient.get(context, "spdr_holdings", publicSourceProperties.spdrHoldingsUrl)
            val holdings = parseHoldings(response.body)
            // 파일 형식이 바뀌어서 몇 개만 읽혔을 때 구성종목이 날아가지 않게 막는다.
            if (holdings.size < MIN_HOLDINGS) throw BusinessException(CollectionErrorCode.HOLDINGS_TOO_FEW)
            jobRunner.inTransaction(context) {
                rawFileRepository.save(rawFileStore.save(context, response, "SPY", 0))
                universeService.seedEtfs()
                universeService.syncSp500(holdings, today)
            }
        }
    }

    // vix랑 ㅎ하이일드 받기
    fun collectFred(context: RunContext, start: LocalDate) {
        if (fredProperties.apiKey.isBlank()) {
            context.addNote("FRED 키 없음: FRED 시리즈 건너뜀")
            return
        }
        listOf(
            MacroSeries.VIX, MacroSeries.HY_SPREAD, MacroSeries.TBILL_3M,
            MacroSeries.VIX_3M, MacroSeries.IG_SPREAD, MacroSeries.CCC_SPREAD, MacroSeries.T10Y3M,
            MacroSeries.T10Y2Y, MacroSeries.NFCI, MacroSeries.STLFSI, MacroSeries.DOLLAR,
        ).forEach { series ->
            jobRunner.auxiliary(context, "FRED:$series") {
                val response = publicDataClient.get(
                    context,
                    "fred_observations",
                    "${fredProperties.baseUrl}/series/observations",
                    mapOf("series_id" to series, "file_type" to "json", "observation_start" to start.toString()),
                    mapOf("api_key" to fredProperties.apiKey),
                )
                val rows = objectMapper.readTree(response.body).path("observations").mapNotNull { node ->
                    // FRED는 값이 없는 날을 점 하나로 준다.
                    val value = node.path("value").asText().toDoubleOrNull()
                    if (value == null) null else LocalDate.parse(node.path("date").asText()) to value
                }
                saveMacro(context, series, "fred", rows, response)
            }
        }
    }

    // 풋콜 받기
    fun collectCboePcr(context: RunContext, date: LocalDate) {
        val response = publicDataClient.get(
            context,
            "cboe_daily",
            "${publicSourceProperties.cboeDailyUrl}/${date}_daily_options",
        )
        val value = parseTotalPcr(objectMapper.readTree(response.body))
        if (value != null) {
            saveMacro(context, MacroSeries.CBOE_TOTAL_PCR, "cboe", listOf(date to value), response, date.toString())
        }
    }

    // cboe 지수 전체 이력을 받아 없는 날짜만 저장, 첫 실행이 과거분 적재다
    fun collectCboeHistory(context: RunContext, name: String) {
        val response = publicDataClient.get(context, "cboe_history", "${publicSourceProperties.cboeHistoryUrl}/${name}_History.csv")
        val rows = parseCboeHistory(String(response.body, Charsets.UTF_8))
        saveMacro(context, name, "cboe", rows, response)
    }

    // cnn 공포탐욕 최근 값, 아직 장이 안 끝난 오늘 값은 넣지 않는다
    // 1차로 CNN 직접 엔드포인트를 브라우저 풀헤더+HTTP/2로 호출하고, 실패하면 GitHub 정적 미러로 폴백한다
    fun collectCnn(context: RunContext, today: LocalDate) {
        if (cnnProperties.userAgent.isBlank()) {
            context.addNote("CNN User-Agent 없음: 공포탐욕 건너뜀")
            return
        }
        val from = today.minusDays(CNN_LOOKBACK_DAYS)
        val primaryError = try {
            val response = publicDataClient.get(
                context,
                "cnn_fear_greed",
                "${publicSourceProperties.cnnFearGreedUrl}/$from",
                headers = cnnHeaders(cnnProperties.userAgent),
                http2 = true,
            )
            val parsed = parseCnnFearGreed(objectMapper.readTree(response.body)).filter { it.first.isBefore(today) }
            if (parsed.isNotEmpty()) {
                val ratings = parsed.mapNotNull { row -> row.third?.let { row.first to it } }.toMap()
                saveMacro(context, MacroSeries.CNN_FEAR_GREED, "cnn", parsed.map { it.first to it.second }, response, ratings = ratings)
                return
            }
            logger.warn("CNN 직접 수집 응답에 유효한 날짜 행이 없어 미러로 폴백한다")
            null
        } catch (e: Exception) {
            rethrowIfInterrupted(e)
            logger.warn("CNN 직접 수집 실패, 미러로 폴백 시도: {}", safeMessage(e))
            e
        }

        if (publicSourceProperties.cnnFearGreedFallbackUrl.isBlank()) {
            if (primaryError != null) throw primaryError
            return
        }

        val fallback = try {
            publicDataClient.get(context, "cnn_fear_greed_mirror", publicSourceProperties.cnnFearGreedFallbackUrl)
        } catch (e: Exception) {
            rethrowIfInterrupted(e)
            if (primaryError != null) e.addSuppressed(primaryError)
            throw e
        }
        val parsed = parseCnnFallbackCsv(String(fallback.body, Charsets.UTF_8))
            .filter { !it.first.isBefore(from) && it.first.isBefore(today) }
        if (parsed.isEmpty() && primaryError != null) throw primaryError
        val ratings = parsed.mapNotNull { row -> row.third?.let { row.first to it } }.toMap()
        saveMacro(
            context,
            MacroSeries.CNN_FEAR_GREED,
            "cnn_mirror",
            parsed.map { it.first to it.second },
            fallback,
            fileKey = "${MacroSeries.CNN_FEAR_GREED}_mirror",
            ratings = ratings,
        )
        context.addNote("CNN 직접 수집 실패로 미러(${parsed.size}건)에서 보완")
    }

    // 폴백으로 삼키면 잡 취소가 사라지므로 인터럽트·취소는 그대로 올린다
    private fun rethrowIfInterrupted(e: Exception) {
        val chain = e.causeChain()
        if (chain.any { it is InterruptedException }) Thread.currentThread().interrupt()
        if (chain.any { it is InterruptedException || it is CancellationException }) throw e
    }

    // fomc 일정 저장
    private fun collectFomc(context: RunContext, today: LocalDate) {
        val response = publicDataClient.get(context, "fed_calendar", publicSourceProperties.fedCalendarUrl)
        val text = String(response.body, Charsets.UTF_8).removePrefix("\uFEFF")
        val events = parseFomc(objectMapper.readTree(text)).filter { !it.isBefore(today) }
        saveEvents(context, response, events.map { EventCalendar(eventDate = it, eventType = EventType.FOMC, symbol = "", title = "FOMC Meeting", source = "fed") }, "fed")
    }

    // cpi랑 고용발표일
    private fun collectFredReleases(context: RunContext, today: LocalDate) {
        if (fredProperties.apiKey.isBlank()) return
        listOf(EventType.CPI to CPI_RELEASE_ID, EventType.JOBS to JOBS_RELEASE_ID).forEach { (type, releaseId) ->
            jobRunner.auxiliary(context, "FRED:release:$type") {
                val response = publicDataClient.get(
                    context,
                    "fred_release_dates",
                    "${fredProperties.baseUrl}/release/dates",
                    mapOf(
                        "release_id" to releaseId.toString(),
                        "file_type" to "json",
                        "include_release_dates_with_no_data" to "true",
                        "realtime_start" to today.toString(),
                        "realtime_end" to "9999-12-31",
                        "sort_order" to "asc",
                    ),
                    mapOf("api_key" to fredProperties.apiKey),
                )
                val dates = objectMapper.readTree(response.body).path("release_dates")
                    .map { LocalDate.parse(it.path("date").asText()) }
                    .filter { !it.isBefore(today) }
                saveEvents(context, response, dates.map { EventCalendar(eventDate = it, eventType = type, symbol = "", title = type.name, source = "fred") }, type.name)
            }
        }
    }

    fun collectEarnings(context: RunContext, today: LocalDate) {
        if (finnhubProperties.apiKey.isBlank()) {
            context.addNote("Finnhub 키 없음: 실적일 건너뜀")
            return
        }
        // 준비 조회 실패는 부가 실패 한 건으로 세고 실적일만 건너뛴다
        var setup: Pair<Set<String>, SessionCalendar>? = null
        jobRunner.auxiliary(context, "FINNHUB:SETUP") { setup = universeService.symbols().toSet() to tradingCalendarService.calendar() }
        val (universe, sessions) = setup ?: return
        val fetched = mutableListOf<EventCalendar>()
        var completeDays = 0
        (0..EARNINGS_LOOKAHEAD_DAYS).map(today::plusDays).forEach { date ->
            jobRunner.auxiliary(context, "FINNHUB:$date") {
                val response = publicDataClient.get(
                    context,
                    "finnhub_earnings",
                    "${finnhubProperties.baseUrl}/calendar/earnings",
                    mapOf("from" to date.toString(), "to" to date.toString()),
                    headers = mapOf("X-Finnhub-Token" to finnhubProperties.apiKey),
                )
                val calendar = objectMapper.readTree(response.body).path("earningsCalendar")
                val truncated = calendar.size() >= FINNHUB_MAX_ROWS
                if (truncated) context.addNote("Finnhub $date 응답이 잘렸을 수 있음")
                val events = calendar.flatMap { node ->
                    shareClasses(node.path("symbol").asText())
                        .filter { it in universe }
                        .map { toEarningsEvent(node, sessions, it) }
                }
                saveEvents(context, response, events, date.toString())
                fetched += events
                if (!truncated) completeDays++
            }
        }
        if (completeDays.toLong() == EARNINGS_LOOKAHEAD_DAYS + 1) {
            jobRunner.auxiliary(context, "FINNHUB:CLEANUP") { removeMovedEarnings(context, sessions, today, fetched) }
        }
    }

    private fun removeMovedEarnings(context: RunContext, sessions: SessionCalendar, today: LocalDate, fetched: List<EventCalendar>) {
        val from = (sessions.next(today.minusDays(1)) ?: today).plusDays(1)
        val keep = fetched.map { Triple(it.eventDate, it.eventType, it.symbol) }.toSet()
        jobRunner.inTransaction(context) {
            val moved = eventCalendarRepository.findByEventDateBetweenOrderByEventDate(from, today.plusDays(EARNINGS_LOOKAHEAD_DAYS))
                .filter { it.eventType == EventType.EARNINGS && it.source == "finnhub" && Triple(it.eventDate, it.eventType, it.symbol) !in keep }
            if (moved.isNotEmpty()) {
                eventCalendarRepository.deleteAll(moved)
                context.addNote("바뀐 실적일 ${moved.size}건 삭제")
            }
        }
    }

    // 거시 지표를 없는 날짜만 저장
    private fun saveMacro(
        context: RunContext,
        series: String,
        provider: String,
        rows: List<Pair<LocalDate, Double>>,
        response: RawResponse,
        fileKey: String = series,
        ratings: Map<LocalDate, String> = emptyMap(),
    ) {
        jobRunner.inTransaction(context) {
            rawFileRepository.save(rawFileStore.save(context, response, fileKey, 0))
            val known = macroDailyRepository.findDates(series).toSet()
            val added = rows.associateBy { it.first }.values.filter { it.first !in known }
                .map { MacroDaily(series = series, obsDate = it.first, value = it.second, provider = provider, receivedAt = response.receivedAt, rating = ratings[it.first]) }
            macroDailyRepository.saveAll(added)
            context.rowsWritten += added.size
        }
    }

    // 일정을 없는 것만 저장
    private fun saveEvents(
        context: RunContext,
        response: RawResponse,
        events: List<EventCalendar>,
        fileKey: String,
    ) {
        jobRunner.inTransaction(context) {
            rawFileRepository.save(rawFileStore.save(context, response, fileKey, 0))
            val distinctEvents = events.distinctBy { Triple(it.eventDate, it.eventType, it.symbol) }
            val added = distinctEvents.filterNot { event ->
                eventCalendarRepository.existsByEventDateAndEventTypeAndSymbol(event.eventDate, event.eventType, event.symbol)
            }
            eventCalendarRepository.saveAll(added)
            context.rowsWritten += added.size
        }
    }

    companion object {
        private const val MIN_HOLDINGS = 400
        // 주간 시리즈인 NFCI와 STLFSI4도 30일이면 최소 네 번은 잡힌다
        private const val FRED_DAILY_LOOKBACK_DAYS = 30L
        private const val CNN_LOOKBACK_DAYS = 14L
        private val CBOE_DATE = DateTimeFormatter.ofPattern("MM/dd/yyyy")
        private const val EARNINGS_LOOKAHEAD_DAYS = 30L
        private const val FINNHUB_MAX_ROWS = 1500
        private const val CPI_RELEASE_ID = 10
        private const val JOBS_RELEASE_ID = 50

        fun toEarningsEvent(
            node: JsonNode,
            sessions: SessionCalendar,
            symbol: String = node.path("symbol").asText(),
        ): EventCalendar {
            val announced = LocalDate.parse(node.path("date").asText())
            val afterClose = node.path("hour").asText() == "amc"
            val eventDate = if (afterClose) sessions.next(announced) ?: announced else announced
            val title = if (afterClose) "실적 발표 ($announced 장 마감 후)" else "실적 발표"
            return EventCalendar(eventDate = eventDate, eventType = EventType.EARNINGS, symbol = symbol, title = title, source = "finnhub")
        }

        private val SHARE_CLASS_PAIRS = listOf("NWS" to "NWSA", "GOOG" to "GOOGL", "FOX" to "FOXA")

        fun shareClasses(symbol: String): List<String> =
            SHARE_CLASS_PAIRS.firstOrNull { symbol == it.first || symbol == it.second }?.toList() ?: listOf(symbol)

        fun parseHoldings(xlsx: ByteArray): Map<String, String> {
            XSSFWorkbook(ByteArrayInputStream(xlsx)).use { workbook ->
                val sheet = workbook.getSheetAt(0)
                val result = linkedMapOf<String, String>()
                var inTable = false
                for (row in sheet) {
                    val first = row.getCell(0)?.toString()?.trim().orEmpty()
                    val second = row.getCell(1)?.toString()?.trim().orEmpty()
                    if (first == "Name" && second == "Ticker") {
                        inTable = true
                        continue
                    }
                    if (!inTable) continue
                    if (first.isEmpty()) break
                    if (second.matches(Regex("[A-Z]+(\\.[A-Z])?"))) result[second] = first
                }
                return result
            }
        }


        fun parseTotalPcr(json: JsonNode): Double? = json.path("ratios")
            .firstOrNull { it.path("name").asText() == "TOTAL PUT/CALL RATIO" }
            ?.path("value")?.asText()?.toDoubleOrNull()

        // 첫 줄은 머리글이고 값은 항상 마지막 열이다. VVIX와 SKEW는 한 열, VIX9D는 종가 열
        fun parseCboeHistory(csv: String): List<Pair<LocalDate, Double>> = csv.lines().drop(1).mapNotNull { line ->
            val cells = line.trim().split(",")
            val value = cells.last().toDoubleOrNull()
            val date = try {
                LocalDate.parse(cells.first(), CBOE_DATE)
            } catch (e: DateTimeParseException) {
                null
            }
            if (date == null || value == null) null else date to value
        }

        // CNN Fastly/Varnish 봇 차단을 피하기 위해 실제 브라우저 CORS 요청과 같은 헤더를 보낸다
        fun cnnHeaders(userAgent: String): Map<String, String> = mapOf(
            "User-Agent" to userAgent,
            "Accept" to "application/json, text/plain, */*",
            "Accept-Language" to "en-US,en;q=0.9",
            "Referer" to "https://edition.cnn.com/markets/fear-and-greed",
            "Origin" to "https://edition.cnn.com",
            "Sec-Fetch-Dest" to "empty",
            "Sec-Fetch-Mode" to "cors",
            "Sec-Fetch-Site" to "cross-site",
        )

        // x는 UTC 밀리초 시각이고 y가 점수, rating이 CNN 구간 글자다
        // 마지막 거래일은 00:00:00Z와 장 마감 시각이 같은 날짜로 두 번 내려와 날짜별 최신 시각 값만 남긴다
        fun parseCnnFearGreed(json: JsonNode): List<Triple<LocalDate, Double, String?>> {
            val byDate = linkedMapOf<LocalDate, Pair<Long, Triple<LocalDate, Double, String?>>>()
            for (node in json.path("fear_and_greed_historical").path("data")) {
                val x = node.path("x").asLong(0)
                val y = node.path("y")
                if (x == 0L || !y.isNumber) continue
                val date = Instant.ofEpochMilli(x).atZone(ZoneOffset.UTC).toLocalDate()
                val rating = node.path("rating").asText("").trim().lowercase().ifEmpty { null }
                val prev = byDate[date]
                if (prev == null || x >= prev.first) {
                    byDate[date] = x to Triple(date, y.asDouble(), rating)
                }
            }
            return byDate.values.map { it.second }
        }

        // GitHub 미러 CSV(Date,Fear Greed,Rating)를 읽는다. 같은 날짜가 중복되면 마지막 줄을 쓴다
        fun parseCnnFallbackCsv(csv: String): List<Triple<LocalDate, Double, String?>> {
            val byDate = linkedMapOf<LocalDate, Triple<LocalDate, Double, String?>>()
            for (line in csv.lines().drop(1)) {
                val cells = line.trim().split(",")
                val value = cells.getOrNull(1)?.trim()?.toDoubleOrNull() ?: continue
                val date = try {
                    LocalDate.parse(cells[0].trim())
                } catch (e: DateTimeParseException) {
                    continue
                }
                val rating = cells.getOrNull(2)?.trim()?.lowercase()?.ifEmpty { null }
                byDate[date] = Triple(date, value, rating)
            }
            return byDate.values.toList()
        }

        fun parseFomc(json: JsonNode): List<LocalDate> {
            val dates = mutableListOf<LocalDate>()
            for (event in json.path("events")) {
                val isFomc = event.path("type").asText() == "FOMC"
                val isMeeting = event.path("title").asText().trim().equals("FOMC Meeting", ignoreCase = true)
                if (!isFomc || !isMeeting) continue

                val month = try {
                    YearMonth.parse(event.path("month").asText())
                } catch (e: DateTimeParseException) {
                    continue
                }
                val lastDay = Regex("\\d+").findAll(event.path("days").asText()).lastOrNull() ?: continue
                dates.add(month.atDay(lastDay.value.toInt()))
            }
            return dates
        }
    }
}
