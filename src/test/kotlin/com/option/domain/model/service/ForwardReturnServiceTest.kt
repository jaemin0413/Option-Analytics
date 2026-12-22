package com.option.domain.model.service

import com.option.domain.market.entity.MarketSession
import com.option.domain.market.entity.StockDaily
import com.option.domain.market.repository.MarketSessionRepository
import com.option.domain.market.repository.StockDailyRepository
import com.option.domain.market.service.TradingCalendarService
import com.option.domain.market.vo.Feeds
import com.option.domain.model.repository.ForwardReturnBatchRepository
import com.option.support.IntegrationTest
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import java.time.Instant
import java.time.LocalDate

class ForwardReturnServiceTest : IntegrationTest() {
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var service: ForwardReturnService
    @Autowired lateinit var forwardReturnBatchRepository: ForwardReturnBatchRepository
    @Autowired lateinit var stockDaily: StockDailyRepository
    @Autowired lateinit var marketSessions: MarketSessionRepository
    @Autowired lateinit var tradingCalendarService: TradingCalendarService

    private val start = LocalDate.of(2026, 1, 1)

    @BeforeEach
    fun clean() {
        jdbc.execute("TRUNCATE forward_return, stock_daily, market_session RESTART IDENTITY CASCADE")
        // 달력 날짜를 모두 거래일로 둔다
        marketSessions.saveAll((0 until 30).map { start.plusDays(it.toLong()).let { d -> MarketSession(d, Instant.now(), Instant.now()) } })
    }

    private fun seed(index: Int, close: Double) {
        stockDaily.save(
            StockDaily(symbol = "AAA", sessionDate = start.plusDays(index.toLong()), feed = Feeds.SIP, openPrice = close, highPrice = close, lowPrice = close, closeRaw = close, closeAdj = close, volume = 1, tradeCount = null, vwap = null, receivedAt = Instant.now()),
        )
    }

    private fun r(index: Int, column: String): Double? =
        jdbc.queryForList("select $column from forward_return where symbol = 'AAA' and base_session = ?", Double::class.javaObjectType, start.plusDays(index.toLong())).single()

    private fun count(): Int = jdbc.queryForObject("select count(*) from forward_return", Int::class.java)!!

    @Test
    fun `처음엔 전 기간을 넣고 다음 날은 빈 칸만 다시 쌓고 분할이면 전체를 다시 쌓는다`() {
        (0 until 22).forEach { seed(it, 100.0 + it) }
        service.refresh("AAA", tradingCalendarService.calendar())
        assertThat(count()).isEqualTo(22)
        assertThat(r(0, "r20")).isEqualTo(120.0 / 100 - 1)
        assertThat(r(2, "r20")).isNull()

        // 새 봉이 하나 들어오면 r20이 비어 있던 기준일이 채워지고 행이 하나 늘어난다
        seed(22, 122.0)
        service.refresh("AAA", tradingCalendarService.calendar())
        assertThat(count()).isEqualTo(23)
        assertThat(r(2, "r20")).isEqualTo(122.0 / 102 - 1)
        assertThat(r(22, "r1")).isNull()

        // 분할로 앞쪽 수정 종가가 절반이 되면 그 종목 전체가 다시 계산된다
        jdbc.update("update stock_daily set close_adj = close_adj / 2 where session_date < ?", start.plusDays(10))
        service.rebuild("AAA", tradingCalendarService.calendar())
        assertThat(count()).isEqualTo(23)
        assertThat(r(0, "r20")).isEqualTo(120.0 / 50 - 1)
    }

    @Test
    fun `과거 봉이 커밋된 뒤 전기간 재계산이 누락돼도 다음 갱신에서 전 기간을 복구한다`() {
        val calendar = tradingCalendarService.calendar()
        // 5..29일 봉만 먼저 쌓인 상태에서 수익률을 채워 둔다 (5..9일은 r20이 완료됨)
        (5 until 30).forEach { seed(it, 100.0 + it) }
        service.refresh("AAA", calendar)
        assertThat(count()).isEqualTo(25)
        assertThat(forwardReturnBatchRepository.findRebuildFrom("AAA")).isEqualTo(start.plusDays(10))

        // 과거 봉(0..4일)이 커밋됐지만 전기간 rebuild가 실패했다고 가정한다
        (0 until 5).forEach { seed(it, 100.0 + it) }
        assertThat(forwardReturnBatchRepository.findRebuildFrom("AAA")).isNull()

        // 다음 정상 갱신에서 누락된 과거 봉까지 전 기간 재계산으로 복구되고, 커밋 뒤에는 증분 기준으로 돌아온다
        service.refresh("AAA", calendar)
        assertThat(count()).isEqualTo(30)
        assertThat(r(0, "r20")).isEqualTo(120.0 / 100.0 - 1)
        assertThat(forwardReturnBatchRepository.findRebuildFrom("AAA")).isEqualTo(start.plusDays(10))
    }
}
