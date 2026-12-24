package com.option.global.apiPayLoad.error

import org.springframework.http.HttpStatus

enum class TradingErrorCode(
    override val httpStatus: HttpStatus,
    override val code: String,
    override val message: String,
) : ErrorCode {
    ACCOUNT_ALREADY_EXISTS(HttpStatus.CONFLICT, "T001", "이미 모의투자 계좌가 있습니다."),
    ACCOUNT_NOT_FOUND(HttpStatus.NOT_FOUND, "T002", "모의투자 계좌가 없습니다."),
    ORDER_NOT_FOUND(HttpStatus.NOT_FOUND, "T003", "주문을 찾을 수 없습니다."),
    IDEMPOTENCY_CONFLICT(HttpStatus.CONFLICT, "T004", "같은 주문 ID로 다른 내용의 주문이 이미 있습니다."),
    INVALID_ORDER(HttpStatus.BAD_REQUEST, "T005", "금액이나 수량 중 하나만, 지정가는 LIMIT에만 지정해야 하며, 예약 금액과 수량이 주문 가능한 범위여야 합니다."),
    ORDER_NOT_CANCELLABLE(HttpStatus.CONFLICT, "T006", "대기 중인 주문만 취소할 수 있습니다."),
    CANCEL_DEADLINE_PASSED(HttpStatus.CONFLICT, "T007", "취소 가능 시각이 지났습니다."),
    UNKNOWN_SYMBOL(HttpStatus.BAD_REQUEST, "T008", "거래할 수 없는 종목입니다."),
    INTAKE_TIMEOUT(HttpStatus.SERVICE_UNAVAILABLE, "T009", "주문 접수 시간이 초과됐습니다. 같은 주문 ID로 다시 시도해 주세요."),
    PRICE_UNAVAILABLE(HttpStatus.CONFLICT, "T010", "최신 시세가 없어 주문할 수 없습니다."),
    SYMBOL_HALTED(HttpStatus.CONFLICT, "T011", "분할 의심으로 거래가 정지된 종목입니다."),
}
