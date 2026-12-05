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
        val changed = mutableListOf<String>()
        context.symbolsTotal = symbols.size
        symbols.chunked(CHUNK).forEach { chunk ->
            jobRunner.isolated(context, chunk.first() + "+") {
                val bars = fetch(context, chunk, previous, end)
                val drifted = jobRunner.inTransaction(context) { store(context, chunk, previous, bars) }
                drifted.forEach { symbol ->
                    refreshAdjusted(context, symbol, end)
                    changed += symbol
                }
            }
        }
        changed += collectLateSymbols(context, previous)
        return changed
    }

    // 새로 편입된 종목은 첫 봉이 늦으니 과거 봉을 받는다
    private fun collectLateSymbols(context: RunContext, previous: LocalDate): List<String> {
        val received = mutableListOf<String>()
        jobRunner.isolated(context, "HISTORY:LATE") {
            val firstDates = stockDailyRepository.findFirstBars().associate { it.symbol to it.firstDate }
            val late = lateSymbols(universeService.symbols(), firstDates)
            if (late.isEmpty()) return@isolated
            context.addNote("과거 봉 받을 종목 ${late.size}개")
            collectHistory(context, firstDates.values.min(), previous, late)
            received += late
        }
        return received
    }

    // 저장된 값 중 volume_adj가 빈 종목의 이력을 다시 받아 채운다
    fun fillVolumeAdj(context: RunContext) {
        val end = context.session.toString()
        stockDailyRepository.findSymbolsWithoutVolumeAdj().forEach { symbol ->
            jobRunner.isolated(context, "VOLUME_ADJ:$symbol") { refreshAdjusted(context, symbol, end) }
        }
    }

    // 초기수집용
    fun collectHistory(
        context: RunContext,
        start: LocalDate,
        end: LocalDate,
        symbols: List<String> = universeService.symbols() + listOf("SPY", "TLT"),
    ) {
        val distinct = symbols.distinct()
        context.symbolsTotal += distinct.size
        distinct.chunked(CHUNK).forEach { chunk ->
            jobRunner.isolated(context, "history:" + chunk.first() + "+") {
                val bars = fetch(context, chunk, start, end.toString())
                jobRunner.inTransaction(context) { store(context, chunk, start, bars, end) }
            }
        }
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
        listOf("raw", "all").forEach { adjustment ->
            val pageParams = params + ("adjustment" to adjustment)
            alpacaClient.forEachPage(context, "stock_bars_$adjustment", "/v2/stocks/bars", pageParams) { response, page, json ->
                files += rawFileStore.save(context, response, symbols.first() + "+", page)
                json.path("bars").fields().forEach { (symbol, list) ->
                    for (bar in list) {
                        val date = bar.etDateOrNull("t") ?: continue
                        if (adjustment == "raw") {
                            raw[symbol to date] = bar
                        } else {
                            adjusted[symbol to date] = bar
                        }
                    }
                }
            }
        }
        jobRunner.inTransaction(context) { rawFileBatchRepository.insertAll(files) }
        return Bars(raw, adjusted)
    }

    // 행 적재
    private fun store(
        context: RunContext,
        symbols: List<String>,
        start: LocalDate,
        bars: Bars,
        end: LocalDate = context.session,
    ): Set<String> {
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
        context.rowsWritten += added.size
        return drifted
    }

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
