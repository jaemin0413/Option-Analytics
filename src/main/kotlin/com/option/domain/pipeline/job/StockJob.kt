package com.option.domain.pipeline.job

import com.option.domain.collection.service.JobRunner
import com.option.domain.collection.service.RunContext
import com.option.domain.collection.service.StockBarCollector
import com.option.domain.collection.vo.DiskRule
import com.option.domain.market.service.TradingCalendarService
import com.option.domain.model.service.ForwardReturnService
import com.option.domain.model.service.HitRateService
import com.option.domain.model.service.ScoringService
import com.option.domain.collection.job.Job
import org.springframework.stereotype.Component

// 주식 일봉
@Component
class StockJob(
    private val stockBarCollector: StockBarCollector,
    private val scoringService: ScoringService,
    private val forwardReturnService: ForwardReturnService,
    private val hitRateService: HitRateService,
    private val tradingCalendarService: TradingCalendarService,
    private val jobRunner: JobRunner,
) : Job {
    override val background = false
    override val diskRule = DiskRule.NONE

    override fun run(context: RunContext) {
        val calendar = tradingCalendarService.calendar()
        val previous = calendar.prev(context.session) ?: context.session.minusDays(1)
        val changed = stockBarCollector.collectSession(context, previous, tradingCalendarService.closeAt(context.session))
        // 뒤 단계가 실패해도 수익률은 이미 커밋됐을 수 있어 끝날 때 한 번 비운다
        try {
            // 수정 종가가 바뀌었거나 과거 봉이 새로 들어온 종목은 수익률을 전 기간 다시 쌓는다
            // 수익률과 채점은 부가 작업이라 실패해도 일봉 수집의 성패를 바꾸지 않는다
            changed.forEach { symbol -> jobRunner.auxiliary(context, "FORWARD:$symbol") { forwardReturnService.rebuild(symbol, calendar) } }
            forwardReturnService.refreshAll(context)
            jobRunner.auxiliary(context, "SCORING") { scoringService.scoreSession(context.session) }
        } finally {
            hitRateService.clearCache()
        }
    }
}
