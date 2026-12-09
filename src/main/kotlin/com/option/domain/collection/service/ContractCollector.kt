package com.option.domain.collection.service

import com.fasterxml.jackson.databind.JsonNode
import com.option.domain.collection.client.AlpacaClient
import com.option.domain.collection.client.RawResponse
import com.option.domain.collection.client.longOrNull
import com.option.domain.collection.client.textOrNull
import com.option.domain.collection.repository.RawFileBatchRepository
import com.option.domain.market.entity.OptionDaily
import com.option.domain.market.repository.OptionDailyBatchRepository
import com.option.domain.market.service.TradingCalendarService
import com.option.domain.market.service.UniverseService
import com.option.domain.market.vo.Feeds
import com.option.domain.market.vo.OptionType
import com.option.domain.market.util.SessionCalendar
import com.option.global.properties.AlpacaProperties
import org.springframework.stereotype.Service
import java.time.Instant
import java.time.LocalDate

// 계약 목록과 미결졔약정 받아오기
@Service
class ContractCollector(
    private val alpacaClient: AlpacaClient,
    private val rawFileStore: RawFileStore,
    private val rawFileBatchRepository: RawFileBatchRepository,
    private val optionDailyBatchRepository: OptionDailyBatchRepository,
    private val alpacaProperties: AlpacaProperties,
    private val universeService: UniverseService,
    private val tradingCalendarService: TradingCalendarService,
    private val jobRunner: JobRunner,
) {

    // 종목 하나씩 순환
    fun collect(context: RunContext) {
        val symbols = universeService.symbols()
        val calendar = tradingCalendarService.calendar()
        context.symbolsTotal += symbols.size
        jobRunner.isolatedAll(context, symbols, alpacaProperties.concurrency) { symbol -> collectSymbol(context, symbol, calendar) }
    }

    // 한 종목씩 끊어서 트랜잭션으로 ㅂ다음
    private fun collectSymbol(context: RunContext, symbol: String, calendar: SessionCalendar) {
        val (contracts, pages, receivedAt) = jobRunner.retryIfEmpty(
            context, symbol, alpacaProperties.rateLimitWait, { it.contracts.isEmpty() },
        ) {
            fetchContracts(context, symbol)
        }
        if (contracts.isEmpty()) return

        val files = pages.map { (page, response) -> rawFileStore.save(context, response, symbol, page) }
        val written = jobRunner.inTransaction(context) {
            rawFileBatchRepository.insertAll(files)
            applyOi(symbol, contracts, context, calendar, receivedAt)
        }
        synchronized(context) { context.rowsWritten += written }
    }

    private data class ContractResponse(
        val contracts: List<JsonNode>,
        val pages: List<Pair<Int, RawResponse>>,
        val receivedAt: Instant,
    )

    private fun fetchContracts(context: RunContext, symbol: String): ContractResponse {
        val contracts = mutableListOf<JsonNode>()
        val pages = mutableListOf<Pair<Int, RawResponse>>()
        var receivedAt = Instant.EPOCH
        alpacaClient.forEachPage(
            context,
            "contracts",
            "/v2/options/contracts",
            mapOf(
                "underlying_symbols" to symbol,
                "status" to "active",
                "limit" to "10000",
                "expiration_date_gte" to context.session.toString(),
                "expiration_date_lte" to context.session.plusYears(3).toString(),
            ),
            trading = true,
        ) { response, page, json ->
            pages.add(page to response)
            json.path("option_contracts").forEach(contracts::add)
            receivedAt = response.receivedAt
        }

        return ContractResponse(contracts, pages, receivedAt)
    }

    // 계약별 미결제약정을 채운다
    private fun applyOi(
        underlying: String,
        contracts: List<JsonNode>,
        context: RunContext,
        calendar: SessionCalendar,
        receivedAt: Instant,
    ): Int {
        val session = context.session
        val rows = mutableMapOf<String, OptionDaily>()
        for (node in contracts) {
            val symbol = node.path("symbol").asText()
            val openInterest = node.longOrNull("open_interest")
            val oiDateText = node.textOrNull("open_interest_date")
            val oiDate = if (oiDateText != null) LocalDate.parse(oiDateText) else null
            val row = rows[symbol]
            if (row == null) {
                rows[symbol] = OptionDaily(
                    contractSymbol = symbol,
                    underlying = underlying,
                    expirationDate = LocalDate.parse(node.path("expiration_date").asText()),
                    strike = node.path("strike_price").asText().toDouble(),
                    optionType = if (node.path("type").asText() == "call") OptionType.CALL else OptionType.PUT,
                    sessionDate = session,
                    provider = Feeds.PROVIDER_ALPACA,
                    feed = Feeds.INDICATIVE,
                    receivedAt = receivedAt,
                    openInterest = openInterest,
                    oiAsOfDate = oiDate,
                    oiDelayDays = oiDate?.let { calendar.countBetween(it, session) },
                )
                continue
            }

            // 한 응답에 중복된 계약이 있으면 유효한 최신 OI만 남긴다.
            val currentOiDate = row.oiAsOfDate
            val isNewer = currentOiDate != null && oiDate != null && oiDate.isAfter(currentOiDate)
            if (openInterest == null || (row.openInterest != null && currentOiDate != null && !isNewer)) continue
            row.openInterest = openInterest
            row.oiAsOfDate = oiDate
            row.oiDelayDays = oiDate?.let { calendar.countBetween(it, session) }
        }
        return optionDailyBatchRepository.insertContracts(rows.values.toList())
    }
}
