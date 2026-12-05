package com.option.domain.model.calculator.ta

// 지표 id와 범주. 목업 rules.ts와 같은 문자열이고 jsonb 키로 그대로 쓴다
object TaRules {
    const val RULES_VERSION = "ta-rules-v1"
    const val CALIBRATION_VERSION = "calib-v1"

    val CATEGORIES = listOf("trend", "momentum", "volatility", "volume", "levels", "positioning", "options", "market")

    // 지표 id에서 범주로, rules.ts 순서 그대로
    val CATEGORY_OF: Map<String, String> = linkedMapOf(
        "ma" to "trend",
        "macd" to "trend",
        "adx" to "trend",
        "donchian" to "trend",
        "ichimoku" to "trend",
        "rsi" to "momentum",
        "stochastic" to "momentum",
        "roc" to "momentum",
        "bollinger" to "volatility",
        "squeeze" to "volatility",
        "atr" to "volatility",
        "rv" to "volatility",
        "obv" to "volume",
        "vr" to "volume",
        "cmf" to "volume",
        "relativeVolume" to "volume",
        "vwap" to "volume",
        "mfi" to "volume",
        "highlow" to "levels",
        "swing" to "levels",
        "maxpain" to "positioning",
        "walls" to "positioning",
        "pcr" to "options",
        "iv" to "options",
        "sentiment" to "market",
        "breadth" to "market",
    )

    val INDICATORS: List<String> = CATEGORY_OF.keys.toList()

    // 값만 보여 주고 투표와 범주 평균에서 뺀다
    val DISPLAY_ONLY = setOf("atr", "rv", "iv")
}
