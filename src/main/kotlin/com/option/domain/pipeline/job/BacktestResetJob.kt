package com.option.domain.pipeline.job

import com.option.domain.collection.job.Job
import com.option.domain.collection.service.RunContext
import com.option.domain.collection.vo.DiskRule
import com.option.domain.model.service.BackfillModelService
import org.springframework.stereotype.Component

// 한 번만 쓰는 작업이다. 백테스트 TA 행을 전부 지운다. 다시 만들려면 backfill-model을 돌린다.
@Component
class BacktestResetJob(
    private val backfillModelService: BackfillModelService,
) : Job {
    override val background = true
    override val diskRule = DiskRule.NONE

    override fun run(context: RunContext) = backfillModelService.resetBacktest(context)
}
