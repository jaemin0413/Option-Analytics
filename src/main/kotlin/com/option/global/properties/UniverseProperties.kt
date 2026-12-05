package com.option.global.properties

import org.springframework.boot.context.properties.ConfigurationProperties

@ConfigurationProperties("universe")
data class UniverseProperties(
    // 이거 빼면 S&P 500과 아래 ETF 전부 수집
    val only: List<String> = emptyList(),
    val indexEtfs: List<String> = listOf("SPY", "QQQ", "IWM", "DIA"),
    val sectorEtfs: List<String> = listOf("XLB", "XLC", "XLE", "XLF", "XLI", "XLK", "XLP", "XLRE", "XLU", "XLV", "XLY"),
    // 여러 종목을 묶은 일반 ETF를 47개 더했다. 레버리지, 인버스, 단일 종목 ETF는 넣지 않았다
    val otherEtfs: List<String> = listOf(
        "VXX", "UVXY", "SVXY", "GLD", "TLT", "HYG",
        "VOO", "IVV", "SPYM", "QQQM", "SCHD", "JEPQ", "JEPI", "QYLD", "QQQI", "GPIQ",
        "ULTY", "SOXX", "SMH", "DRAM", "MAGS", "NASA", "EWY", "KWEB", "FXI", "VNQ",
        "IGV", "KRE", "GDX", "EEM", "EWZ", "XBI", "ARKK", "URA", "SILJ", "MSOS",
        "RSP", "GDXJ", "EWT", "COPX", "URNM", "VGT", "BUG", "EWJ",
        "ITA", "XAR", "UFO", "QTUM", "CIBR", "AIQ", "BOTZ", "TAN", "REMX",
    ),
)
