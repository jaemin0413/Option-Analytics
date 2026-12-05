package com.option.domain.market.vo

enum class OptionType { CALL, PUT }

enum class SymbolGroup { INDEX_ETF, SECTOR_ETF, OTHER_ETF, STOCK }

enum class EventType { EARNINGS, FOMC, CPI, JOBS }

object Feeds { // 데이터 출처
    const val PROVIDER_ALPACA = "alpaca"
    const val INDICATIVE = "indicative"
    const val OPRA = "opra"
    const val SIP = "sip"
}

object MacroSeries { // 매크로 관련
    const val VIX = "VIXCLS"
    const val HY_SPREAD = "BAMLH0A0HYM2"
    const val TBILL_3M = "DTB3"
    const val CBOE_TOTAL_PCR = "CBOE_TOTAL_PCR"
    const val VIX_3M = "VXVCLS"
    const val IG_SPREAD = "BAMLC0A0CM"
    const val CCC_SPREAD = "BAMLH0A3HYC"
    const val T10Y3M = "T10Y3M"
    const val T10Y2Y = "T10Y2Y"
    const val NFCI = "NFCI"
    const val STLFSI = "STLFSI4"
    const val DOLLAR = "DTWEXBGS"
    const val VVIX = "VVIX"
    const val SKEW = "SKEW"
    const val VIX_9D = "VIX9D"
    const val CNN_FEAR_GREED = "CNN_FEAR_GREED"
}
