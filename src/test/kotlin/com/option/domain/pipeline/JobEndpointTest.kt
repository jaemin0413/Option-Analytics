package com.option.domain.pipeline

import com.option.domain.pipeline.endpoint.JobEndpoint
import com.option.support.IntegrationTest
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.actuate.endpoint.InvalidEndpointRequestException

class JobEndpointTest : IntegrationTest() {
    @Autowired lateinit var jobEndpoint: JobEndpoint

    @Test
    fun `작업 이름은 클래스 이름에서 나오고 없는 이름은 거절한다`() {
        assertThat(jobEndpoint.list()).containsExactly(
            "backfill", "backfill-model", "backtest-reset", "bootstrap", "contract", "publish", "seed", "snapshot", "stock",
        )
        assertThatThrownBy { jobEndpoint.run("nope", null) }.isInstanceOf(InvalidEndpointRequestException::class.java)
        assertThatThrownBy { jobEndpoint.run("minute-bar", "2026-11-01") }
            .isInstanceOf(InvalidEndpointRequestException::class.java)
        // 일일 작업은 거래일이 아니면 시작하지 않는다.
        assertThatThrownBy { jobEndpoint.run("snapshot", "2026-11-01") }.isInstanceOf(InvalidEndpointRequestException::class.java)
    }
}
