package com.option.global.properties

import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.Duration

@ConfigurationProperties("hit-rate")
data class HitRateProperties(
    val permitWait: Duration,
    val connectionWait: Duration,
    val calculationTimeout: Duration,
)
