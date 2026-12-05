package com.option.global.properties

import org.springframework.boot.context.properties.ConfigurationProperties

@ConfigurationProperties("cnn")
class CnnProperties(
    val userAgent: String,
)
