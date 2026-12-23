package com.option.domain.trading.service

import com.option.domain.market.repository.MarketSessionRepository
import com.option.domain.trading.dto.AccountResponse
import com.option.domain.trading.dto.CreateAccountRequest
import com.option.domain.trading.dto.OrderAcceptOutcome
import com.option.domain.trading.dto.OrderCommand
import com.option.domain.trading.dto.OrderResponse
import com.option.domain.trading.dto.PlaceOrderRequest
import com.option.domain.trading.dto.RequestHasher
import com.option.domain.trading.intake.OrderIntake
import com.option.domain.trading.repository.TradingJdbcRepository
import com.option.domain.trading.vo.OrderSide
import com.option.global.apiPayLoad.error.AuthErrorCode
import com.option.global.apiPayLoad.error.TradingErrorCode
import com.option.global.apiPayLoad.exception.BusinessException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.CompletableFuture

@Service
@Transactional(readOnly = true)
class TradingService(
    private val repository: TradingJdbcRepository,
    private val orderIntake: OrderIntake,
    private val marketSessions: MarketSessionRepository,
    private val clock: Clock,
) {
    @Transactional
    fun createAccount(accountId: Long, request: CreateAccountRequest): AccountResponse {
        if (!repository.lockUser(accountId)) throw BusinessException(AuthErrorCode.USER_NOT_FOUND)
        if (!repository.createAccount(accountId, request.initialCashCents)) {
            throw BusinessException(TradingErrorCode.ACCOUNT_ALREADY_EXISTS)
        }
        return getAccount(accountId)
    }

    fun getAccount(accountId: Long): AccountResponse =
        repository.findAccountWithPositions(accountId) ?: throw BusinessException(TradingErrorCode.ACCOUNT_NOT_FOUND)

    // 접수를 기다리는 동안 DB 커넥션을 잡지 않는다. 트랜잭션은 intake가 연다
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    fun placeOrder(accountId: Long, request: PlaceOrderRequest): CompletableFuture<OrderAcceptOutcome> {
        val valid = when (request.side) {
            OrderSide.BUY -> request.amountCents != null && request.quantity == null
            OrderSide.SELL -> request.quantity != null && request.amountCents == null
        }
        if (!valid) throw BusinessException(TradingErrorCode.INVALID_ORDER)

        val symbol = request.symbol.uppercase()
        val acceptedAt = clock.instant().truncatedTo(ChronoUnit.MICROS)
        return orderIntake.submit(
            OrderCommand(
                accountId = accountId,
                clientOrderId = request.clientOrderId,
                requestHash = RequestHasher.hash(accountId, symbol, request.side, request.amountCents, request.quantity),
                symbol = symbol,
                side = request.side,
                amountCents = request.amountCents,
                quantity = request.quantity?.setScale(6),
                acceptedAt = acceptedAt,
                eligibleFrom = acceptedAt.truncatedTo(ChronoUnit.MINUTES).plusSeconds(60),
            ),
        )
    }

    fun getOrder(accountId: Long, clientOrderId: UUID): OrderResponse =
        repository.findOrder(accountId, clientOrderId)?.toResponse() ?: throw BusinessException(TradingErrorCode.ORDER_NOT_FOUND)

    fun listOrders(accountId: Long, limit: Int): List<OrderResponse> =
        repository.findOrders(accountId, limit.coerceIn(1, 200)).map { it.toResponse() }

    @Transactional
    fun cancelOrder(accountId: Long, clientOrderId: UUID): OrderResponse =
        repository.cancelOrder(accountId, clientOrderId, { clock.instant().truncatedTo(ChronoUnit.MICROS) }, ::cancelDeadline).toResponse()

    // 장중 접수는 체결 가능 시각까지, 장외 접수는 그 뒤 첫 개장까지. 주문 시각 기준이라 마감 뒤에 다시 열리지 않는다
    private fun cancelDeadline(eligibleFrom: Instant): Instant {
        val session = marketSessions.findFirstByCloseAtAfterOrderByOpenAt(eligibleFrom) ?: return eligibleFrom
        return maxOf(eligibleFrom, session.openAt)
    }
}
