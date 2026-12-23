package com.option.domain.market.vo

import com.option.domain.market.entity.Instrument

// 기타 ETF는 S&P 500 구성 파일처럼 이름을 주는 출처가 없어 한글 이름을 직접 둔다
object EtfNames {
    val OTHER_ETF_NAMES: Map<String, String> = mapOf(
        "VXX" to "VIX 단기 선물 ETN",
        "UVXY" to "VIX 단기 선물 일간 1.5배 레버리지 ETF",
        "SVXY" to "VIX 단기 선물 일간 -0.5배 인버스 ETF",
        "GLD" to "금 ETF",
        "TLT" to "미국 장기채 ETF",
        "HYG" to "하이일드 회사채 ETF",
        "VOO" to "뱅가드 S&P 500 ETF",
        "IVV" to "아이셰어즈 S&P 500 ETF",
        "SPYM" to "SPDR 포트폴리오 S&P 500 ETF",
        "QQQM" to "인베스코 나스닥 100 ETF",
        "SCHD" to "슈왑 미국 배당주 ETF",
        "JEPQ" to "JP모건 나스닥 프리미엄 인컴 ETF",
        "JEPI" to "JP모건 주식 프리미엄 인컴 ETF",
        "QYLD" to "글로벌X 나스닥 100 커버드콜 ETF",
        "QQQI" to "NEOS 나스닥 100 하이 인컴 ETF",
        "GPIQ" to "골드만삭스 나스닥 100 프리미엄 인컴 ETF",
        "ULTY" to "일드맥스 울트라 옵션 인컴 ETF",
        "SOXX" to "아이셰어즈 반도체 ETF",
        "SMH" to "반에크 반도체 ETF",
        "DRAM" to "라운드힐 메모리 반도체 ETF",
        "MAGS" to "라운드힐 매그니피센트 7 ETF",
        "NASA" to "테마 우주 혁신 ETF",
        "EWY" to "한국 증시 ETF",
        "KWEB" to "중국 인터넷 ETF",
        "FXI" to "중국 대형주 ETF",
        "VNQ" to "미국 리츠 ETF",
        "IGV" to "북미 소프트웨어 ETF",
        "KRE" to "미국 지역은행 ETF",
        "GDX" to "금광 기업 ETF",
        "EEM" to "신흥국 증시 ETF",
        "EWZ" to "브라질 증시 ETF",
        "XBI" to "미국 바이오테크 ETF",
        "ARKK" to "아크 혁신 성장주 ETF",
        "URA" to "우라늄·원자력 ETF",
        "SILJ" to "중소형 은광 기업 ETF",
        "MSOS" to "미국 대마초 산업 ETF",
        "RSP" to "S&P 500 동일가중 ETF",
        "GDXJ" to "중소형 금광 기업 ETF",
        "EWT" to "대만 증시 ETF",
        "COPX" to "구리 채굴 기업 ETF",
        "URNM" to "스프로트 우라늄 채굴 ETF",
        "VGT" to "뱅가드 정보기술 ETF",
        "BUG" to "글로벌X 사이버보안 ETF",
        "EWJ" to "일본 증시 ETF",
        "ITA" to "미국 항공우주·방산 ETF",
        "XAR" to "S&P 항공우주·방산 ETF",
        "UFO" to "우주 산업 ETF",
        "QTUM" to "양자컴퓨팅·AI ETF",
        "CIBR" to "퍼스트트러스트 사이버보안 ETF",
        "AIQ" to "글로벌X AI·빅데이터 ETF",
        "BOTZ" to "글로벌X 로보틱스·AI ETF",
        "TAN" to "태양광 에너지 ETF",
        "REMX" to "희토류·전략금속 ETF",
    )

    fun otherEtfName(symbol: String): String? = OTHER_ETF_NAMES[symbol]

    // DB 백필 전에도 응답에 한글 이름이 나가도록 조회 때 덮어쓴다
    fun displayName(symbol: String, storedName: String?): String? = OTHER_ETF_NAMES[symbol] ?: storedName

    fun displayName(instrument: Instrument): String? = displayName(instrument.symbol, instrument.name)
}
