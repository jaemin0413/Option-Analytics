package com.option.domain.trading.vo

import com.fasterxml.jackson.annotation.JsonCreator

enum class OrderSide {
    BUY, SELL;

    companion object {
        // 기본 변환은 0이나 "1"을 순번으로 받는다. 이름만 받는다
        @JvmStatic @JsonCreator
        fun from(value: String) = valueOf(value)
    }
}

enum class OrderType {
    MARKET, LIMIT;

    companion object {
        @JvmStatic @JsonCreator
        fun from(value: String) = valueOf(value)
    }
}

enum class OrderStatus { OPEN, FILLED, CANCELLED, REJECTED, EXPIRED }

enum class RejectReason { INSUFFICIENT_CASH, INSUFFICIENT_POSITION, ZERO_FILL, PRICE_BUFFER_EXCEEDED }

enum class LedgerEventType { DEPOSIT, RESERVE, CANCEL_RELEASE, EXPIRE_RELEASE, FILL_BUY, FILL_SELL }

enum class SignalType { FOLLOW, CONTRARIAN, NEUTRAL }
