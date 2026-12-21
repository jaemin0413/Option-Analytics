package com.option.domain.collection.service

import com.fasterxml.jackson.databind.JsonNode
import com.option.domain.collection.client.AlpacaClient
import com.option.domain.collection.client.RawResponse
import com.option.domain.collection.client.doubleOrNull
import com.option.domain.collection.client.etDateOrNull
import com.option.domain.collection.client.instantOrNull
import com.option.domain.collection.client.longOrNull
import com.option.domain.collection.repository.RawFileBatchRepository
import com.option.domain.market.entity.OptionDaily
import com.option.domain.market.repository.OptionDailyBatchRepository
import com.option.domain.market.service.UniverseService
import com.option.domain.market.util.MarketTime
import com.option.domain.market.util.OccSymbol
import com.option.domain.market.vo.Feeds
import com.option.global.apiPayLoad.error.CollectionErrorCode
import com.option.global.apiPayLoad.exception.BusinessException
import com.option.global.properties.AlpacaProperties
import org.springframework.stereotype.Service
import java.time.Instant
import java.time.LocalDate

// 전 종목 옵션 스냅샷 수집
@Service
class SnapshotCollector(
    private val alpacaClient: AlpacaClient,
    private val rawFileStore: RawFileStore,
    private val rawFileBatchRepository: RawFileBatchRepository,
    private val optionDailyBatchRepository: OptionDailyBatchRepository,
    private val alpacaProperties: AlpacaProperties,
    private val universeService: UniverseService,
    private val jobRunner: JobRunner,
) {
    // 종목을 하나씩 돌면서 스냅샷 받기
    fun collect(context: RunContext) {
        val symbols = universeService.symbols()
        context.symbolsTotal = symbols.size
        jobRunner.isolatedAll(context, symbols, alpacaProperties.concurrency) { symbol -> collectSymbol(context, symbol) }
    }

    // 종목별로 페이지 모으고 저장
    private fun collectSymbol(context: RunContext, symbol: String) {
        val (rows, pages) = jobRunner.retryIfEmpty(context, symbol, alpacaProperties.rateLimitWait, { it.first.isEmpty() }) {
            fetchSnapshots(context, symbol)
        }
        if (rows.isEmpty()) return

        val files = pages.map { (page, response) -> rawFileStore.save(context, response, symbol, page) }
        val written = jobRunner.inTransaction(context) {
            rawFileBatchRepository.insertAll(files)
            optionDailyBatchRepository.insertSnapshots(rows)
        }
        synchronized(context) { context.rowsWritten += written }
    }

    private fun fetchSnapshots(context: RunContext, symbol: String): Pair<List<OptionDaily>, List<Pair<Int, RawResponse>>> {
        val rows = mutableListOf<OptionDaily>()
        val pages = mutableListOf<Pair<Int, RawResponse>>()
        alpacaClient.forEachPage(
            context,
            "snapshots",
            "/v1beta1/options/snapshots/$symbol",
            mapOf("feed" to Feeds.INDICATIVE, "limit" to "1000"),
            symbol = symbol,
        ) { response, page, json ->
            pages.add(page to response)
            json.path("snapshots").fields().forEach { (contract, snapshot) ->
                val row = toRow(symbol, contract, snapshot, context.session, response.receivedAt)
                if (row != null) {
                    rows.add(row)
                } else {
                    // 대표 사유는 첫 건만 남기고 건수는 센다
                    if (context.count("occ_skipped") == 1L) context.addNote("OCC 형식 불일치 제외 예: $contract")
                }
            }
        }
        return rows to pages
    }

    companion object {
        // 스냅샷에서 계약별 시세 행을 만든다
        fun toRow(
            underlying: String,
            contract: String,
            snapshot: JsonNode,
            session: LocalDate,
            receivedAt: Instant,
            ): OptionDaily? {
            val occ = OccSymbol.parse(contract) ?: return null
            val bar = snapshot.path("dailyBar")
            val quote = snapshot.path("latestQuote")
            val trade = snapshot.path("latestTrade")
            val greeks = snapshot.path("greeks")
            val barDate = bar.etDateOrNull("t")
            val priceAsOf = quote.instantOrNull("t")
            val quoteDate = priceAsOf?.atZone(MarketTime.ET)?.toLocalDate()
            val tradeDate = trade.etDateOrNull("t")
            val latestDate = maxOf(barDate ?: session, quoteDate ?: session, tradeDate ?: session)
            if (latestDate.isAfter(session)) {
                throw BusinessException(
                    CollectionErrorCode.SNAPSHOT_SESSION_MISMATCH,
                    mapOf("session" to session, "sourceSession" to latestDate, "contract" to contract),
                )
            }
            return OptionDaily(
                contractSymbol = contract,
                underlying = underlying,
                expirationDate = occ.expiration,
                strike = occ.strike,
                optionType = occ.type,
                sessionDate = session,
                provider = Feeds.PROVIDER_ALPACA,
                feed = Feeds.INDICATIVE,
                receivedAt = receivedAt,
                barDate = barDate,
                openPrice = bar.doubleOrNull("o"),
                highPrice = bar.doubleOrNull("h"),
                lowPrice = bar.doubleOrNull("l"),
                closePrice = bar.doubleOrNull("c"),
                volume = bar.longOrNull("v"),
                tradeCount = bar.longOrNull("n"),
                vwap = bar.doubleOrNull("vw"),
                bid = quote.doubleOrNull("bp"),
                ask = quote.doubleOrNull("ap"),
                lastPrice = trade.doubleOrNull("p"),
                impliedVol = snapshot.doubleOrNull("impliedVolatility"),
                delta = greeks.doubleOrNull("delta"),
                gamma = greeks.doubleOrNull("gamma"),
                theta = greeks.doubleOrNull("theta"),
                vega = greeks.doubleOrNull("vega"),
                rho = greeks.doubleOrNull("rho"),
                priceAsOf = priceAsOf,
            )
        }
    }
}
