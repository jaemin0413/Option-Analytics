package com.option.domain.pipeline.endpoint

import com.option.domain.collection.job.Job
import com.option.domain.pipeline.service.PipelineService
import com.option.global.apiPayLoad.exception.BusinessException
import com.option.global.apiPayLoad.error.CollectionErrorCode
import org.springframework.boot.actuate.endpoint.InvalidEndpointRequestException
import org.springframework.boot.actuate.endpoint.web.WebEndpointResponse
import org.springframework.boot.actuate.endpoint.annotation.Endpoint
import org.springframework.boot.actuate.endpoint.annotation.ReadOperation
import org.springframework.boot.actuate.endpoint.annotation.Selector
import org.springframework.boot.actuate.endpoint.annotation.WriteOperation
import org.springframework.lang.Nullable
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.time.format.DateTimeParseException

// 한번쓰고버릴거 대비용
@Component
@Endpoint(id = "jobs")
class JobEndpoint(
    jobs: List<Job>,
    private val pipelineService: PipelineService,
) {
    private val byName = jobs.filter { it.manual }.associateBy { it.name }

    @ReadOperation
    fun list(): Set<String> = byName.keys.toSortedSet()

    // 이름으로 작업 찾아서 돌리기
    // 202는 접수 성공일 뿐이다. 이후 결과는 runId로 로그에서 찾는다.
    @WriteOperation
    fun run(@Selector name: String, @Nullable session: String?): WebEndpointResponse<Map<String, Any?>> {
        val job = byName[name] ?: throw InvalidEndpointRequestException("없는 작업입니다: $name", "unknown job")
        val date = try {
            session?.let(LocalDate::parse)
        } catch (e: DateTimeParseException) {
            throw InvalidEndpointRequestException("날짜 형식이 올바르지 않습니다: $session", "invalid session")
        }
        try {
            val context = pipelineService.runManual(job, date)
            return WebEndpointResponse(
                mapOf("runId" to context.runId, "job" to job.name, "session" to context.session, "status" to "ACCEPTED"),
                202,
            )
        } catch (e: BusinessException) {
            val body = mapOf("code" to e.errorCode.code, "message" to e.message) + (e.detail ?: emptyMap())
            // 점유·접수 거절은 요청 자체의 오류가 아니라 상태 충돌이라 본문과 함께 409·503으로 돌려준다
            return when (e.errorCode) {
                CollectionErrorCode.JOB_ALREADY_RUNNING, CollectionErrorCode.JOB_REJECTED ->
                    WebEndpointResponse(body, e.errorCode.httpStatus.value())
                else -> throw InvalidEndpointRequestException(e.message ?: "실행할 수 없습니다", e.errorCode.code)
            }
        }
    }
}
