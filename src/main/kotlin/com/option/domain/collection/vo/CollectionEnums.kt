package com.option.domain.collection.vo

import com.fasterxml.jackson.core.JsonProcessingException
import com.option.global.apiPayLoad.error.CollectionErrorCode
import com.option.global.apiPayLoad.exception.BusinessException
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.web.client.HttpClientErrorException
import org.springframework.web.client.HttpServerErrorException
import org.springframework.web.client.RestClientException
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.http.HttpTimeoutException
import java.util.concurrent.CancellationException
import javax.net.ssl.SSLException

// 디스크가 모자랄 때 멈추는 기준이다. 백필이 먼저 멈추고, 그다음 본 수집이 멈춘다. 계산과 채점은 안 멈춘다.
enum class DiskRule { BACKGROUND, COLLECTION, NONE }

// 순환 참조로 무한 순회하지 않게 원인 사슬은 최대 32단계까지만 본다
internal fun Throwable.causeChain(): List<Throwable> = generateSequence(this) { it.cause }.take(32).toList()

enum class FailureCategory {
    TIMEOUT, NETWORK, RATE_LIMIT, SERVER_ERROR, CLIENT_ERROR, PARSE, DB_CONSTRAINT, DISK,
    SESSION_MISMATCH, WINDOW_CLOSED, RETRY_WOULD_EXCEED_WINDOW, CANCELLED, OTHER;

    companion object {
        // 원인 사슬 전체를 보고 위에서부터 처음 맞는 분류를 쓴다
        fun of(e: Throwable): FailureCategory {
            val chain = e.causeChain()
            fun has(test: (Throwable) -> Boolean) = chain.any(test)
            fun code(it: Throwable) = (it as? BusinessException)?.errorCode
            return when {
                // 감싼 인터럽트·취소(ResourceAccessException(IOException(InterruptedException)) 등)는 NETWORK보다 먼저 본다. 소켓 타임아웃은 취소가 아니다
                has { it is InterruptedException || it is CancellationException } -> CANCELLED
                has { it is HttpTimeoutException || it is SocketTimeoutException } -> TIMEOUT
                has { it is SSLException } -> CLIENT_ERROR
                has { it is HttpClientErrorException.TooManyRequests } -> RATE_LIMIT
                has { it is HttpServerErrorException } -> SERVER_ERROR
                has { it is HttpClientErrorException } -> CLIENT_ERROR
                has { it is JsonProcessingException } -> PARSE
                // 응답을 읽다 끊긴 경우(EOF·연결 재설정)는 RestClientException이 IOException을 감싼다. 파일·DB 오류는 여기 들어오지 않는다
                has { it is RestClientException } && has { it is IOException } -> NETWORK
                has { it is DataIntegrityViolationException } -> DB_CONSTRAINT
                has { code(it) == CollectionErrorCode.SNAPSHOT_SESSION_MISMATCH } -> SESSION_MISMATCH
                has { code(it) == CollectionErrorCode.SNAPSHOT_WINDOW_CLOSED } -> WINDOW_CLOSED
                has { code(it) == CollectionErrorCode.SNAPSHOT_RETRY_WOULD_EXCEED_WINDOW } -> RETRY_WOULD_EXCEED_WINDOW
                else -> OTHER
            }
        }
    }
}

// 메트릭 라벨은 name.lowercase() (success/partial/failed)
enum class RunStatus { SUCCESS, PARTIAL, FAILED }

enum class Trigger { SCHEDULED, MANUAL }
