package com.option.domain.trading.intake

import com.option.domain.trading.dto.OrderAcceptOutcome
import com.option.domain.trading.dto.OrderCommand
import com.option.domain.trading.repository.TradingJdbcRepository
import com.option.global.apiPayLoad.error.TradingErrorCode
import com.option.global.apiPayLoad.exception.BusinessException
import com.option.global.properties.TradingProperties
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.dao.QueryTimeoutException
import org.springframework.stereotype.Component
import org.springframework.transaction.CannotCreateTransactionException
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionTimedOutException
import org.springframework.transaction.support.TransactionTemplate
import java.util.concurrent.CompletableFuture

// 바로 저장: 요청 스레드가 단건 트랜잭션으로 저장한다
@Component
@ConditionalOnProperty(name = ["trading.intake.mode"], havingValue = "direct", matchIfMissing = true)
class DirectOrderIntake(
    private val repository: TradingJdbcRepository,
    private val meterRegistry: MeterRegistry,
    properties: TradingProperties,
    transactionManager: PlatformTransactionManager,
) : OrderIntake {
    private val logger = LoggerFactory.getLogger(DirectOrderIntake::class.java)
    private val transaction = TransactionTemplate(transactionManager).apply { timeout = properties.intake.txTimeoutSeconds }

    init {
        require(properties.intake.txTimeoutSeconds > 0) { "txTimeoutSeconds는 1 이상이어야 합니다" }
    }

    override fun submit(command: OrderCommand): CompletableFuture<OrderAcceptOutcome> {
        val outcome = try {
            transaction.execute { repository.accept(listOf(command)).single() }!!
        } catch (e: QueryTimeoutException) {
            throw timeout(e)
        } catch (e: TransactionTimedOutException) {
            throw timeout(e)
        } catch (e: CannotCreateTransactionException) {
            // 커넥션을 못 얻은 것이라 저장 전이다
            throw timeout(e)
        }
        if (outcome.result == OrderAcceptOutcome.Result.CREATED) {
            // 이미 커밋된 주문이 메트릭 오류로 500이 되면 안 된다
            try {
                meterRegistry.counter("trading.orders.accepted", "status", outcome.order!!.status.name).increment()
            } catch (e: Exception) {
                logger.warn("메트릭 기록 실패", e)
            }
        }
        return CompletableFuture.completedFuture(outcome)
    }

    // 같은 주문 ID로 다시 보내면 되므로 500이 아니라 재시도 가능한 503으로 알린다
    private fun timeout(cause: Exception): BusinessException {
        logger.warn("주문 접수 시간 초과", cause)
        return BusinessException(TradingErrorCode.INTAKE_TIMEOUT)
    }
}
