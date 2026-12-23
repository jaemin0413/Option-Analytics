package com.option.global.properties

import org.springframework.boot.context.properties.ConfigurationProperties

@ConfigurationProperties("trading")
data class TradingProperties(
    val intake: Intake = Intake(),
    val fill: Fill = Fill(),
    val minuteBar: MinuteBar = MinuteBar(),
) {
    data class Intake(val mode: String = "direct", val txTimeoutSeconds: Int = 3)

    data class Fill(val splitGuardRatio: Double = 0.40)

    data class MinuteBar(val delayMinutes: Long = 16, val retentionDays: Int = 5) {
        val lateArrivalMinutes: Long = 5
        val settlementDelayMinutes: Long get() = delayMinutes + lateArrivalMinutes
    }
}
