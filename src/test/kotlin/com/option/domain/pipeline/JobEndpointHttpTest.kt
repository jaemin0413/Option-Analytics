package com.option.domain.pipeline

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.option.domain.collection.job.Job
import com.option.domain.collection.service.RunContext
import com.option.domain.collection.vo.DiskRule
import com.option.support.IntegrationTest
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.test.web.server.LocalManagementPort
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class GateJob : Job {
    val release = CountDownLatch(1)
    override val background = true
    override val diskRule = DiskRule.NONE
    override fun run(context: RunContext) {
        release.await(15, TimeUnit.SECONDS)
    }
}

class OtherJob : Job {
    override val background = true
    override val diskRule = DiskRule.NONE
    override fun run(context: RunContext) = Unit
}

@TestConfiguration
class GateJobsConfig {
    @Bean fun gateJob() = GateJob()

    @Bean fun otherJob() = OtherJob()
}

// 실제 HTTP로 관리 포트에 요청해 상태 코드와 본문을 확인한다
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(GateJobsConfig::class)
class JobEndpointHttpTest : IntegrationTest() {
    @LocalManagementPort var port = 0
    @Autowired lateinit var gate: GateJob
    @Autowired lateinit var mapper: ObjectMapper

    private val http = HttpClient.newHttpClient()

    private fun post(job: String, body: String = "{}"): Pair<Int, JsonNode> {
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/actuator/jobs/$job"))
            .header("Content-Type", "application/json")
            .timeout(Duration.ofSeconds(10))
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        return response.statusCode() to mapper.readTree(response.body().ifBlank { "{}" })
    }

    @Test
    fun `접수 202 중복 409 거절 503 잘못된 요청 400을 실제 응답으로 낸다`() {
        val (accepted, first) = post("gate")
        assertThat(accepted).isEqualTo(202)
        assertThat(first["status"].asText()).isEqualTo("ACCEPTED")
        assertThat(first["job"].asText()).isEqualTo("gate")
        val session = first["session"].asText()

        val (conflict, duplicate) = post("gate", """{"session":"$session"}""")
        assertThat(conflict).isEqualTo(409)
        assertThat(duplicate["runId"].asText()).isEqualTo(first["runId"].asText())

        // 게이트가 스레드 하나를 잡고 있어 다른 잡은 접수되지 못한다
        val (rejected, _) = post("other")
        assertThat(rejected).isEqualTo(503)

        assertThat(post("nope").first).isEqualTo(400)
        assertThat(post("gate", """{"session":"not-a-date"}""").first).isEqualTo(400)
        assertThat(post("snapshot", """{"session":"2026-11-01"}""").first).isEqualTo(400)

        gate.release.countDown()
        // 끝나면 점유가 풀려 같은 잡을 새 runId로 다시 받는다
        var again: Pair<Int, JsonNode> = 0 to first
        await().atMost(Duration.ofSeconds(10)).until {
            again = post("gate", """{"session":"$session"}""")
            again.first == 202
        }
        assertThat(again.second["runId"].asText()).isNotEqualTo(first["runId"].asText())
        // 거절됐던 잡의 점유도 풀려 있다
        await().atMost(Duration.ofSeconds(10)).until { post("other").first == 202 }
    }
}
