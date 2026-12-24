package com.option.domain.trading.controller

import com.option.domain.trading.dto.AccountResponse
import com.option.domain.trading.dto.CreateAccountRequest
import com.option.domain.trading.dto.MinuteBarsResponse
import com.option.domain.trading.dto.OrderAcceptOutcome.Result
import com.option.domain.trading.dto.OrderResponse
import com.option.domain.trading.dto.PlaceOrderRequest
import com.option.domain.trading.dto.QuoteResponse
import com.option.domain.trading.dto.SYMBOL_PATTERN
import com.option.domain.trading.dto.SignalReportResponse
import com.option.domain.trading.service.TradingService
import com.option.global.apiPayLoad.error.CommonErrorCode
import com.option.global.apiPayLoad.error.TradingErrorCode
import com.option.global.apiPayLoad.exception.BusinessException
import com.option.global.apiPayLoad.response.ApiResponse
import com.option.global.security.annotation.UserId
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.Valid
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.util.UUID
import java.util.concurrent.CompletableFuture

@Tag(name = "모의투자", description = "계좌, 주문, 시그널 리포트, 시세")
@RestController
@RequestMapping("/api/trading")
class TradingController(
    private val tradingService: TradingService,
) {
    @Operation(summary = "계좌 개설", description = "시작 현금(센트)을 정해 계좌를 만듭니다.")
    @PostMapping("/account")
    @ResponseStatus(HttpStatus.CREATED)
    fun createAccount(@UserId userId: Long, @Valid @RequestBody request: CreateAccountRequest): ApiResponse<AccountResponse> =
        ApiResponse.ok(tradingService.createAccount(userId, request))

    @Operation(summary = "계좌 조회", description = "현금, 보유 종목별 원가·평가 금액·손익, 계좌 자산 합계. " +
        "분할 의심으로 정지한 종목은 halted=true이고 평가값과 계좌 평가 합계가 null")
    @GetMapping("/account")
    fun getAccount(@UserId userId: Long): ApiResponse<AccountResponse> = ApiResponse.ok(tradingService.getAccount(userId))

    @Operation(summary = "주문 접수", description = "새 주문은 201, 같은 주문 ID 재시도는 200. 잔고 부족은 status REJECTED로 저장합니다. " +
        "orderType은 MARKET(기본) 또는 LIMIT이며 limitPrice는 LIMIT에만 필요합니다. " +
        "LIMIT은 당일 유효하고 전량 체결만 합니다. " +
        "장중 MARKET은 당일의 새 분봉이 있고 정지·분할 의심이 아니면 그 종가로 바로 체결해 FILLED(부족하면 REJECTED)로 돌려줍니다. " +
        "나머지는 OPEN으로 두고 분봉이 수집되면 체결합니다.")
    @PostMapping("/orders")
    fun placeOrder(
        @UserId userId: Long,
        @Valid @RequestBody request: PlaceOrderRequest,
    ): CompletableFuture<ResponseEntity<ApiResponse<OrderResponse>>> =
        tradingService.placeOrder(userId, request).thenApply { outcome ->
            val status = when (outcome.result) {
                Result.CREATED -> HttpStatus.CREATED
                Result.DUPLICATE -> HttpStatus.OK
                Result.CONFLICT -> throw BusinessException(TradingErrorCode.IDEMPOTENCY_CONFLICT)
                Result.ACCOUNT_NOT_FOUND -> throw BusinessException(TradingErrorCode.ACCOUNT_NOT_FOUND)
            }
            ResponseEntity.status(status).body(ApiResponse.ok(outcome.order!!.toResponse()))
        }

    @Operation(summary = "주문 목록", description = "최근 주문부터")
    @GetMapping("/orders")
    fun listOrders(@UserId userId: Long, @RequestParam(defaultValue = "50") limit: Int): ApiResponse<List<OrderResponse>> =
        ApiResponse.ok(tradingService.listOrders(userId, limit))

    @Operation(summary = "주문 조회")
    @GetMapping("/orders/{clientOrderId}")
    fun getOrder(@UserId userId: Long, @PathVariable clientOrderId: UUID): ApiResponse<OrderResponse> =
        ApiResponse.ok(tradingService.getOrder(userId, clientOrderId))

    @Operation(summary = "주문 취소", description = "LIMIT은 대기 중이고 공개된 분봉이 체결 조건을 충족하기 전까지. " +
        "MARKET은 즉시 체결되지 않은 대기 주문만, 체결 대상 분봉이 공개(16분 지연)되기 전까지")
    @DeleteMapping("/orders/{clientOrderId}")
    fun cancelOrder(@UserId userId: Long, @PathVariable clientOrderId: UUID): ApiResponse<OrderResponse> =
        ApiResponse.ok(tradingService.cancelOrder(userId, clientOrderId))

    @Operation(
        summary = "시그널 리포트",
        description = "등급을 따른 매매와 거스른 매매의 수익 비교. " +
            "avgForwardReturn5d는 매도 체결일이 아니라 주문에 적용된 발표의 기준일부터 5거래일 수익률. " +
            "분할 의심으로 정지한 종목의 평가손익은 0",
    )
    @GetMapping("/signal-report")
    fun getSignalReport(@UserId userId: Long): ApiResponse<SignalReportResponse> =
        ApiResponse.ok(tradingService.getSignalReport(userId))

    @Operation(summary = "지연 시세", description = "주문 화면용 15분 지연 가격과 등급. 지금 시장가를 넣으면 바로 체결되는 경우 " +
        "estimatedFillBarAt은 그 분봉, estimatedConfirmAt은 지금입니다. " +
        "그 밖의 체결 예정 시각은 정규장 기준이며 거래가 없는 분에는 늦어질 수 있습니다.")
    @GetMapping("/quotes/{symbol}")
    fun getQuote(@UserId userId: Long, @PathVariable symbol: String): ApiResponse<QuoteResponse> {
        requireSymbol(symbol)
        return ApiResponse.ok(tradingService.getQuote(symbol))
    }

    @Operation(
        summary = "분봉 조회",
        description = "15분 지연 1분봉 OHLCV를 오래된 봉부터. days는 최근 거래일 수이며 1에서 보관 일수 사이로 맞춥니다.",
    )
    @GetMapping("/quotes/{symbol}/bars")
    fun getMinuteBars(
        @UserId userId: Long,
        @PathVariable symbol: String,
        @RequestParam(defaultValue = "5") days: Int,
    ): ApiResponse<MinuteBarsResponse> {
        requireSymbol(symbol)
        return ApiResponse.ok(tradingService.getMinuteBars(symbol, days))
    }

    private fun requireSymbol(symbol: String) {
        if (!symbol.matches(Regex(SYMBOL_PATTERN))) throw BusinessException(CommonErrorCode.INVALID_REQUEST)
    }
}
