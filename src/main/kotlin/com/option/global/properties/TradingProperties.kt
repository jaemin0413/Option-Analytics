package com.option.global.properties

import org.springframework.boot.context.properties.ConfigurationProperties

@ConfigurationProperties("trading")
data class TradingProperties(
    val intake: Intake = Intake(),
    val fill: Fill = Fill(),
    val minuteBar: MinuteBar = MinuteBar(),
    val order: Order = Order(),
) {
    data class Intake(val mode: String = "direct", val txTimeoutSeconds: Int = 3)

    data class Fill(val splitGuardRatio: Double = 0.40)

    // 즉시 체결하지 않는 수량 매수·금액 매도를 접수할 때 최신가에 두는 여유
    data class Order(val bufferRatio: Double = 0.10) {
        init {
            require(bufferRatio >= 0 && bufferRatio < 1) { "bufferRatio는 0 이상 1 미만이어야 합니다" }
        }
    }

    data class MinuteBar(val delayMinutes: Long = 16, val retentionDays: Int = 5) {
        val lateArrivalMinutes: Long = 5

        val settlementGraceMinutes: Long = 1
        val settlementDelayMinutes: Long get() = delayMinutes + settlementGraceMinutes
        val expiryDelayMinutes: Long get() = delayMinutes + lateArrivalMinutes
    }
}
