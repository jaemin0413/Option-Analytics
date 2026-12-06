package com.option.global.properties

import org.springframework.boot.context.properties.ConfigurationProperties

@ConfigurationProperties("public-source")
data class PublicSourceProperties(
    val spdrHoldingsUrl: String = "https://www.ssga.com/us/en/intermediary/library-content/products/fund-data/etfs/us/holdings-daily-us-en-spy.xlsx",
    val cboeDailyUrl: String = "https://cdn.cboe.com/data/us/options/market_statistics/daily",
    val cboeHistoryUrl: String = "https://cdn.cboe.com/api/global/us_indices/daily_prices",
    val cnnFearGreedUrl: String = "https://production.dataviz.cnn.io/index/fearandgreed/graphdata",
    val cnnFearGreedFallbackUrl: String = "https://raw.githubusercontent.com/whit3rabbit/fear-greed-data/main/datasets/cnn_fear_greed.csv",
    val fedCalendarUrl: String = "https://www.federalreserve.gov/json/calendar.json",
)
