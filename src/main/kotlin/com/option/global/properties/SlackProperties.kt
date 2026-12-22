package com.option.global.properties

import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.Duration

@ConfigurationProperties("slack")
class SlackProperties(
    val jobWebhookUrl: String = "",
    val timeout: Duration = Duration.ofSeconds(3),
)
