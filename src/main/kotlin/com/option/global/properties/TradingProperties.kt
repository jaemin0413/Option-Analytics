package com.option.global.properties

import org.springframework.boot.context.properties.ConfigurationProperties

@ConfigurationProperties("trading")
data class TradingProperties(
    val intake: Intake = Intake(),
    val fill: Fill = Fill(),
) {
    data class Intake(val mode: String = "direct", val txTimeoutSeconds: Int = 3)

    data class Fill(val splitGuardRatio: Double = 0.40)
}
