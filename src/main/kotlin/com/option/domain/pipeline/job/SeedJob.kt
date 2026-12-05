package com.option.domain.pipeline.job

import com.option.domain.collection.job.Job
import com.option.domain.collection.service.RunContext
import com.option.domain.collection.service.SeedCollector
import com.option.domain.collection.vo.DiskRule
import org.springframework.stereotype.Component

// 한 번만 쓰는 작업이다. 리소스의 과거 자료를 넣는다.
@Component
class SeedJob(
    private val seedCollector: SeedCollector,
) : Job {
    override val background = true
    override val diskRule = DiskRule.NONE

    override fun run(context: RunContext) = seedCollector.seed(context)
}
