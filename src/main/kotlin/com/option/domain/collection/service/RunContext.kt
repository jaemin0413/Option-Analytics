package com.option.domain.collection.service

import com.fasterxml.jackson.core.JsonProcessingException
import com.option.domain.collection.job.Job
import org.springframework.web.client.RestClientResponseException
import com.option.domain.collection.vo.FailureCategory
import com.option.domain.collection.vo.RunStatus
import com.option.domain.collection.vo.Trigger
import com.option.domain.collection.vo.causeChain
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

// 작업상태 기록용
class RunContext(
    val job: Job, // 원본 파일 값
    val session: LocalDate, // 어느 거래일 데이터를 받을지
    val startedAt: Instant, // 저장 파일의 receivedAt
) {
    // 자동 재시도는 같은 runId를 쓰고, 운영자 재실행은 새 RunContext라 새 runId를 받는다
    val runId: UUID = UUID.randomUUID()
    @Volatile var trigger: Trigger = Trigger.SCHEDULED

    // 이 시각을 넘겨서는 재요청하지 않는다 (스냅샷 복구 시간)
    @Volatile var deadline: Instant? = null

    // 핵심 단위(종목·묶음) 집계. 여러 스레드에서 바꿀 때는 synchronized(context), 읽는 쪽 가시성은 @Volatile
    @Volatile var symbolsTotal: Int = 0
    @Volatile var symbolsOk: Int = 0
    @Volatile var symbolsRecovered: Int = 0
    @Volatile var symbolsFailed: Int = 0
    @Volatile var rowsWritten: Long = 0

    // 부가 작업(달력, 외부 지표 등) 집계. 핵심 판정과 섞지 않는다
    @Volatile var auxOk: Int = 0
    @Volatile var auxFailed: Int = 0

    // 잡 자체가 끝난 이유 (디스크 차단, 잡 오류, 취소). null이면 본문이 정상 반환됨
    @Volatile var endReason: FailureCategory? = null

    // 시간이나 디스크 때문에 끝까지 못 갔으면 true
    @Volatile var stoppedEarly: Boolean = false

    private val notes = mutableListOf<String>()
    private val failureList = mutableListOf<UnitFailure>()
    private val countMap = ConcurrentHashMap<String, Long>()
    private val retryFlag = ThreadLocal<Boolean>()

    val failures: List<UnitFailure> get() = synchronized(failureList) { failureList.toList() }

    // 끝날 때 로그에 같이 찍을 메모
    fun addNote(text: String) {
        synchronized(notes) { notes += text }
    }

    fun notes(): String = synchronized(notes) { notes.joinToString("; ") }

    // 파싱 제외, 이전 OI 사용 같은 부수 통계. 증가한 값을 돌려줘 호출자가 잠금 없이 첫 발생 여부를 알 수 있다
    fun count(key: String, n: Long = 1): Long = countMap.merge(key, n, Long::plus)!!

    fun counts(): Map<String, Long> = countMap.toSortedMap()

    // 현재 스레드의 단위가 재시도를 거쳤다고 표시한다. 성공하면 복구 수로 센다
    fun noteRetry() = retryFlag.set(true)

    internal fun startUnit() = retryFlag.remove()

    internal fun retryState(): Boolean? = retryFlag.get()

    internal fun restoreRetry(state: Boolean?) = if (state == null) retryFlag.remove() else retryFlag.set(state)

    internal fun unitRetried(): Boolean = (retryFlag.get() == true).also { retryFlag.remove() }

    internal fun addFailure(failure: UnitFailure) {
        synchronized(failureList) { failureList += failure }
    }
}

data class UnitFailure(
    val unit: String,
    val core: Boolean,
    val stage: String?,
    val category: FailureCategory,
    val attempts: Int,
    val impact: Int,
    val message: String?,
)

data class JobResult(val runId: UUID, val status: RunStatus, val reason: FailureCategory?)

// 수집기가 어느 단계에서 몇 번 시도 끝에 실패했는지 JobRunner에 넘긴다
// 메시지에는 응답 본문·URL·키가 들어가지 않는다 (원인 객체는 보존하되 로그에는 sanitizedTrace만 쓴다)
class StageFailure(val stage: String, val attempts: Int, cause: Throwable) : RuntimeException(safeMessage(cause), cause)

private val SECRET = Regex("(?i)(api[_-]?key|secret[_-]?key|token|secret|password|authorization)([\"']?\\s*[=:]\\s*[\"']?)(Bearer\\s+)?[^&\\s\"',}]+")
private val URL = Regex("(?i)\\b[a-z][a-z0-9+.-]*://\\S+")

internal fun sanitizeText(text: String?): String? =
    text?.replace(SECRET, "$1$2***")?.replace(URL, "<url>")?.take(300)

// Spring 응답/JSON 예외는 본문을 메시지에 싣기 때문에 상태 코드·종류만 남긴다
internal fun safeMessage(e: Throwable): String? {
    val chain = e.causeChain()
    chain.firstNotNullOfOrNull { it as? RestClientResponseException }?.let { return "HTTP ${it.statusCode.value()}" }
    chain.firstOrNull { it is JsonProcessingException }?.let { return "JSON 파싱 실패 ${it.javaClass.simpleName}" }
    // 최하위 원인에 메시지가 없으면(NPE·EOFException 등) 상위 예외의 문맥 메시지를 쓴다
    return sanitizeText(chain.asReversed().firstNotNullOfOrNull { it.message })
}

// 원인 체인의 클래스명과 원본 스택 프레임만 복사한다. 메시지는 sanitize된 것만 쓴다
internal fun sanitizedTrace(e: Throwable): Throwable {
    val chain = e.causeChain()
    val names = chain.joinToString(" <- ") { it.javaClass.simpleName }
    return RuntimeException("$names: ${safeMessage(e)}").also { it.stackTrace = chain.last().stackTrace }
}
