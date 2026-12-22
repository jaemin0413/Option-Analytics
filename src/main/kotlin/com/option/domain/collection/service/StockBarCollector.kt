package com.option.domain.collection.service

import com.fasterxml.jackson.databind.JsonNode
import com.option.domain.collection.client.AlpacaClient
import com.option.domain.collection.client.doubleOrNull
import com.option.domain.collection.client.etDateOrNull
import com.option.domain.collection.client.longOrNull
import com.option.domain.collection.entity.RawFile
import com.option.domain.collection.repository.RawFileBatchRepository
import com.option.domain.market.entity.StockDaily
import com.option.domain.market.repository.StockDailyBatchRepository
import com.option.domain.market.repository.StockDailyRepository
import com.option.domain.market.service.UniverseService
import com.option.domain.market.vo.Feeds
import org.springframework.stereotype.Service
import java.time.Instant
import java.time.LocalDate
import kotlin.math.abs

// 주식 일봉 수집
@Service
class StockBarCollector(
    private val alpacaClient: AlpacaClient,
    private val rawFileStore: RawFileStore,
    private val rawFileBatchRepository: RawFileBatchRepository,
    private val stockDailyRepository: StockDailyRepository,
    private val stockDailyBatchRepository: StockDailyBatchRepository,
    private val universeService: UniverseService,
    private val jobRunner: JobRunner,
) {
    private data class Bars(val raw: Map<Pair<String, LocalDate>, JsonNode>, val adjusted: Map<Pair<String, LocalDate>, JsonNode>)

    // 매일 수집하는 거. 수익률을 다시 쌓아야 할 종목을 돌려준다
    fun collectSession(context: RunContext, previous: LocalDate, closeAt: Instant?): List<String> {
        // 날짜만 보내면 Alpaca가 그날 뉴욕 자정까지로 읽어서, 다음 날 아침 수집이 무료 구독의 최근 SIP 제한에 걸려 403이 난다
        val end = closeAt?.toString() ?: context.session.toString()
        val symbols = universeService.symbols()
        val changed = linkedSetOf<String>()
        context.symbolsTotal = symbols.size
        symbols.chunked(CHUNK).forEach { chunk ->
            // 요청 하나가 실패하면 묶음 하나, 영향 종목은 묶음 크기만큼으로 센다
            var drifted = emptySet<String>()
            jobRunner.isolated(context, chunk.first() + "+", chunk.size) {
                val bars = fetch(context, chunk, previous, end)
                drifted = store(context, chunk, previous, bars).drifted
            }
            // 묶음 적재가 끝난 뒤 종목마다 따로 돌린다. 보정 실패가 핵심 집계나 다음 묶음에 번지지 않는다
            drifted.forEach { symbol ->
                jobRunner.auxiliary(context, "REFRESH_ADJ:$symbol") {
                    refreshAdjusted(context, symbol, end)
                    changed += symbol
                }
            }
        }
        changed += collectLateSymbols(context, previous)
        return changed.toList()
    }

    // 새로 편입된 종목은 첫 봉이 늦으니 과거 봉을 받는다
    private fun collectLateSymbols(context: RunContext, previous: LocalDate): List<String> {
        var setup: Pair<LocalDate, List<String>>? = null
        jobRunner.auxiliary(context, "HISTORY:LATE:SETUP") {
            val firstDates = stockDailyRepository.findFirstBars().associate { it.symbol to it.firstDate }
            val late = lateSymbols(universeService.symbols(), firstDates)
            if (late.isNotEmpty()) setup = firstDates.values.min() to late
        }
        val (start, late) = setup ?: return emptyList()
        context.addNote("과거 봉 받을 종목 ${late.size}개")
        return collectHistory(context, start, previous, late, auxiliary = true).toList()
    }

    // 저장된 값 중 volume_adj가 빈 종목의 이력을 다시 받아 채운다
    fun fillVolumeAdj(context: RunContext) {
        val end = context.session.toString()
        stockDailyRepository.findSymbolsWithoutVolumeAdj().forEach { symbol ->
            jobRunner.auxiliary(context, "VOLUME_ADJ:$symbol") { refreshAdjusted(context, symbol, end) }
        }
    }

    // 초기 수집과 편입 종목 보완 모두 묶음별로 격리한다. 실제로 추가된 종목만 재계산한다.
    fun collectHistory(
        context: RunContext,
        start: LocalDate,
        end: LocalDate,
        symbols: List<String> = universeService.symbols() + listOf("SPY", "TLT"),
        auxiliary: Boolean = false,
    ): Set<String> {
        val distinct = symbols.distinct()
        val received = linkedSetOf<String>()
        if (!auxiliary) context.symbolsTotal += distinct.size
        distinct.chunked(CHUNK).forEach { chunk ->
            val load: () -> Unit = {
                val bars = fetch(context, chunk, start, end.toString())
                received += store(context, chunk, start, bars, end).inserted
            }
            if (auxiliary) {
                jobRunner.auxiliary(context, "HISTORY:LATE:" + chunk.first() + "+", load)
            } else {
                jobRunner.isolated(context, "history:" + chunk.first() + "+", chunk.size, load)
            }
        }
        return received
    }

    // 종가 분리해서 저장
    private fun fetch(context: RunContext, symbols: List<String>, start: LocalDate, end: String): Bars {
        val files = mutableListOf<RawFile>()
        val raw = mutableMapOf<Pair<String, LocalDate>, JsonNode>()
        val adjusted = mutableMapOf<Pair<String, LocalDate>, JsonNode>()
        val params = mapOf(
            "symbols" to symbols.joinToString(","),
            "timeframe" to "1Day",
            "start" to start.toString(),
            "end" to end,
            "feed" to Feeds.SIP,
            "limit" to "10000",
        )
        // 보완 요청은 같은 응답 파일명이 겹치지 않게 page 번호를 이어 붙인다
        var fileSeq = 0
        fun load(adjustment: String, targets: List<String>, missing: Set<Pair<String, LocalDate>>? = null) {
            val target = if (adjustment == "raw") raw else adjusted
            val pageParams = params + ("adjustment" to adjustment) + ("symbols" to targets.joinToString(","))
            alpacaClient.forEachPage(context, "stock_bars_$adjustment", "/v2/stocks/bars", pageParams) { response, _, json ->
                files += rawFileStore.save(context, response, symbols.first() + "+", fileSeq++)
                // 정상 0건은 bars가 빈 객체다. 없거나 객체가 아니면 응답이 깨진 것이다
                check(json.path("bars").isObject) { "stock_bars_$adjustment 응답 형식 오류" }
                json.path("bars").fields().forEach { (symbol, list) ->
                    for (bar in list) {
                        val date = bar.etDateOrNull("t") ?: continue
                        val key = symbol to date
                        // 보완 요청은 기간 전체를 다시 받으므로, 이미 맞춰 둔 봉을 덮어쓰지 않는다.
                        if (missing == null || key in missing) target[key] = bar
                    }
                }
            }
            // 보완 요청이 200이어도 빠진 봉이 남으면 해당 부가 작업만 실패로 집계한다.
            if (missing != null) {
                val unresolved = missing.count { it !in target }
                check(unresolved == 0) { "stock_bars_$adjustment 보완 후에도 $unresolved 건 누락" }
            }
        }
        load("raw", symbols)
        load("all", symbols)
        // 한쪽에만 있는 (종목, 날짜)는 빠진 쪽만 한 번 더 받는다. 양쪽 모두 없는 날짜는 여기서 알 수 없다
        val rawOnly = raw.keys - adjusted.keys
        val adjustedOnly = adjusted.keys - raw.keys
        // 보완 실패는 부가 실패로 세고, 이미 짝이 맞은 봉은 그대로 적재한다
        if (rawOnly.isNotEmpty() || adjustedOnly.isNotEmpty()) {
            // 한쪽 보완이 실패해도 다른 쪽은 시도하도록 따로 부른다
            if (rawOnly.isNotEmpty()) jobRunner.auxiliary(context, "BAR_GAP_REPAIR_ALL:" + symbols.first() + "+") {
                load("all", rawOnly.map { it.first }.distinct(), rawOnly)
            }
            if (adjustedOnly.isNotEmpty()) jobRunner.auxiliary(context, "BAR_GAP_REPAIR_RAW:" + symbols.first() + "+") {
                load("raw", adjustedOnly.map { it.first }.distinct(), adjustedOnly)
            }
        }
        val gap = (raw.keys - adjusted.keys) + (adjusted.keys - raw.keys)
        if (rawOnly.isNotEmpty() || adjustedOnly.isNotEmpty()) {
            context.count("stock_bar_gap_repaired", (rawOnly + adjustedOnly).count { it !in gap }.toLong())
        }
        if (gap.isNotEmpty()) {
            context.count("stock_bar_gap", gap.size.toLong())
            context.addNote("raw/all 불일치 ${gap.size}건 예: ${gap.take(3).joinToString { "${it.first}@${it.second}" }}")
        }
        jobRunner.inTransaction(context) { rawFileBatchRepository.insertAll(files) }
        return Bars(raw, adjusted)
    }

    private data class StoredBars(val drifted: Set<String>, val inserted: Set<String>, val rows: Int)

    // 트랜잭션이 커밋된 뒤에만 저장 건수와 재계산 대상을 반영한다.
    private fun store(
        context: RunContext,
        symbols: List<String>,
        start: LocalDate,
        bars: Bars,
        end: LocalDate = context.session,
    ): StoredBars = jobRunner.inTransaction(context) {
        val existing = stockDailyRepository.findBySymbolInAndSessionDateBetween(symbols, start, end)
            .associateBy { it.symbol to it.sessionDate }
        val drifted = mutableSetOf<String>()
        val added = bars.raw.mapNotNull { (key, bar) ->
            val adjustedBar = bars.adjusted[key] ?: return@mapNotNull null
            val adjusted = adjustedBar.path("c").asDouble()
            val found = existing[key]
            if (found != null) {
                if (abs(found.closeAdj - adjusted) > found.closeAdj * ADJUST_TOLERANCE) drifted += key.first
                return@mapNotNull null
            }
            StockDaily(
                symbol = key.first,
                sessionDate = key.second,
                feed = Feeds.SIP,
                openPrice = bar.path("o").asDouble(),
                highPrice = bar.path("h").asDouble(),
                lowPrice = bar.path("l").asDouble(),
                closeRaw = bar.path("c").asDouble(),
                closeAdj = adjusted,
                volume = bar.path("v").asLong(),
                tradeCount = bar.longOrNull("n"),
                vwap = bar.doubleOrNull("vw"),
                volumeAdj = adjustedBar.longOrNull("v"),
                receivedAt = context.startedAt,
            )
        }
        stockDailyBatchRepository.insertAll(added)
        StoredBars(drifted, added.mapTo(linkedSetOf()) { it.symbol }, added.size)
    }.also { context.rowsWritten += it.rows }

    // 종가 달라졌으면 이력을 받아와서 수정함
    fun refreshAdjusted(context: RunContext, symbol: String, end: String) {
        val rows = stockDailyRepository.findBySymbolOrderBySessionDate(symbol)
        val first = rows.firstOrNull()?.sessionDate ?: return
        val adjusted = mutableMapOf<LocalDate, JsonNode>()
        alpacaClient.forEachPage(
            context,
            "stock_bars_refresh",
            "/v2/stocks/bars",
            mapOf(
                "symbols" to symbol,
                "timeframe" to "1Day",
                "start" to first.toString(),
                "end" to end,
                "feed" to Feeds.SIP,
                "adjustment" to "all",
                "limit" to "10000",
            ),
        ) { _, _, json ->
            // 정상 0건은 bars가 빈 객체다. bars가 없거나 객체가 아니면 응답이 깨진 것이다
            check(json.path("bars").isObject) { "stock_bars_refresh 응답 형식 오류 symbol=$symbol" }
            json.path("bars").path(symbol).forEach { bar ->
                val date = bar.etDateOrNull("t")
                if (date != null) {
                    adjusted[date] = bar
                }
            }
        }
        jobRunner.inTransaction(context) {
            for (row in rows) {
                val bar = adjusted[row.sessionDate]
                if (bar != null) {
                    row.closeAdj = bar.path("c").asDouble()
                    row.volumeAdj = bar.longOrNull("v")
                }
            }
            stockDailyRepository.saveAll(rows)
        }
    }

    companion object {
        private const val CHUNK = 100
        private const val ADJUST_TOLERANCE = 1e-5

        // 저장된 가장 이른 날짜가 기준이다. 첫 봉이 그보다 일주일 넘게 늦은 종목만 고른다
        // shortcut: 부트스트랩 시작일을 따로 저장하지 않고 저장된 가장 이른 날짜로 대신함, 설정값이 생기면 그걸로 바꾼다
        // shortcut: 상장한 지 얼마 안 된 종목은 매일 다시 요청됨, 사용자가 받아들였다
        fun lateSymbols(symbols: List<String>, firstDates: Map<String, LocalDate>): List<String> {
            if (firstDates.isEmpty()) return emptyList()
            val limit = firstDates.values.min().plusDays(LATE_DAYS)
            return symbols.filter { symbol ->
                val first = firstDates[symbol]
                first != null && first.isAfter(limit)
            }
        }

        private const val LATE_DAYS = 7L
    }
}
