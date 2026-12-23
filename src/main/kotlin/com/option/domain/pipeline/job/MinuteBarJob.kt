package com.option.domain.pipeline.job

import com.option.domain.collection.job.Job
import com.option.domain.collection.service.JobRunner
import com.option.domain.collection.service.MinuteBarCollector
import com.option.domain.collection.service.RunContext
import com.option.domain.collection.vo.DiskRule
import com.option.domain.trading.engine.FillEngine
import com.option.domain.trading.repository.FillJdbcRepository
import com.option.domain.trading.service.TradingSymbolCache
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicReference

// 1분봉 수집 뒤 모의투자 체결·만료
@Component
class MinuteBarJob(
    private val minuteBarCollector: MinuteBarCollector,
    private val fillEngine: FillEngine,
    private val tradingSymbolCache: TradingSymbolCache,
    private val jobRunner: JobRunner,
    private val fills: FillJdbcRepository,
) : Job {
    // 분마다 돌아서 Slack에 알리지 않는다
    override val background = true
    override val diskRule = DiskRule.NONE
    override val manual = false

    private val lastPrunedSession = AtomicReference<LocalDate?>()

    override fun run(context: RunContext) {
        jobRunner.auxiliary(context, "SYMBOL_CACHE") { tradingSymbolCache.refresh() }
        // 수집이 실패하면 여기서 끝난다. 덜 받은 분봉으로 체결·만료하지 않는다
        val collected = minuteBarCollector.collect(context, fills.activeSymbols())
        val watermark = collected.watermark ?: return

        val filled = fillEngine.fill(watermark)
        context.count("orders_filled", filled.filled.toLong())
        context.count("rejected", filled.rejected.toLong())
        context.count("split_guard_skipped", filled.splitGuardSkipped.toLong())
        context.count("failed_accounts", filled.failedAccountIds.size.toLong())

        // 마감 봉이 없어도 지난 거래일 주문은 매번 정리한다
        val expired = collected.expireCutoff?.let(fillEngine::expireOrders)
        if (expired != null) {
            context.count("orders_expired", expired.expired.toLong())
            context.count("failed_accounts", expired.failedAccountIds.size.toLong())
        }

        // 계좌 실패가 SUCCESS로 남지 않게 한다
        val failed = (filled.failedAccountIds + expired?.failedAccountIds.orEmpty()).toSet()
        jobRunner.auxiliary(context, "FILL_ACCOUNTS") { check(failed.isEmpty()) { "계좌 ${failed.size}개 처리 실패" } }

        val session = collected.closedSession ?: return
        if (lastPrunedSession.get() != session) {
            jobRunner.auxiliary(context, "MINUTE_BAR_PRUNE") {
                minuteBarCollector.pruneOldBars(context, session)
                lastPrunedSession.set(session)
            }
        }
    }
}
