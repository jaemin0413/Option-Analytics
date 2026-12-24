package com.option.domain.model.dto.response

import com.option.domain.market.entity.Instrument
import com.option.domain.market.vo.EtfNames
import com.option.domain.market.vo.SymbolGroup
import com.option.domain.model.calculator.ta.Grade
import com.option.domain.model.vo.ExpiryType
import com.option.domain.model.vo.HitRateMode
import io.swagger.v3.oas.annotations.media.Schema
import java.time.LocalDate

data class TickerItemResponse(
    val symbol: String,
    val name: String?,
    val group: SymbolGroup,
) {
    companion object {
        fun from(instrument: Instrument) = TickerItemResponse(instrument.symbol, EtfNames.displayName(instrument), instrument.symbolGroup)
    }
}

data class ScreenerItemResponse(
    val symbol: String,
    val name: String?,
    val group: SymbolGroup,
    val grade: Grade,
    val score: Double,
    val split: Boolean,
    @Schema(description = "발표 기준일 원종가. 종목 상세의 close와 같다. 없으면 null")
    val close: Double?,
    @Schema(description = "직전 거래일 대비 수정 종가 등락률, 퍼센트. 기준일이나 직전 거래일 봉이 없으면 null")
    val changePercent: Double?,
    @Schema(description = "기준일까지 최근 최대 20개 봉의 수정 종가, 날짜 오름차순. 분할·배당 뒤에는 close와 단위가 다를 수 있다")
    val recentCloses: List<Double>,
    val categories: List<CategoryResponse>,
    @Schema(description = "직전 공개 발표의 판단(등급, 점수, 8개 범주). 직전 행이 없으면 null")
    val prior: JudgedResponse?,
)

data class ScreenerResponse(
    val publication: PublicationResponse,
    @Schema(description = "등급 변화를 비교한 직전 공개 발표의 기준일. 없으면 null")
    val changesSince: LocalDate?,
    @Schema(description = "점수 높은 순, 같으면 심볼 순")
    val items: List<ScreenerItemResponse>,
)

data class IndicatorResponse(
    val id: String,
    val value: Double?,
    val extra: Double?,
    val vote: Double?,
    val displayOnly: Boolean,
)

data class StrikeResponse(
    val strike: Double,
    val put: Long,
    val call: Long,
)

data class OptionsResponse(
    val put: Double?,
    val pain: Double?,
    val call: Double?,
    val gex: Double?,
    val pcr: Double?,
    val pcrRank: Double?,
    val oiPcr: Double?,
    @Schema(description = "30일 IV, 퍼센트")
    val iv: Double?,
    val ivRank: Double?,
    @Schema(description = "30일 25델타 풋 IV - 콜 IV, 퍼센트포인트")
    val skew: Double?,
    @Schema(description = "IV30 / IV60")
    val term: Double?,
    val low: Double?,
    val high: Double?,
    @Schema(description = "주간 1σ 가격폭")
    val sigma: Double?,
    @Schema(description = "고른 만기 종류. 이번 주 만기가 있으면 WEEKLY, 없고 월물이 있으면 MONTHLY, 둘 다 없으면 null. put, pain, call, strikes는 이 만기 하나에서 나오고 gex는 이 만기까지 누적한 값이다")
    val expiryType: ExpiryType?,
    @Schema(description = "고른 만기. 주간과 월물 만기가 모두 없으면 null")
    val strikesExpiry: LocalDate?,
    @Schema(description = "행사가 내림차순. 현재가 ±2σ(σ가 없으면 주간 RV 폭) 안과 풋 벽, 콜 벽, 맥스페인 행사가")
    val strikes: List<StrikeResponse>,
)

data class TickerDetailResponse(
    val publication: PublicationResponse,
    val analysis: SummaryResponse,
    @Schema(description = "지표 26개, rules.ts 순서")
    val indicators: List<IndicatorResponse>,
    @Schema(description = "옵션 자료가 없으면 null")
    val options: OptionsResponse?,
)

data class BarResponse(
    val time: LocalDate,
    val open: Double,
    val high: Double,
    val low: Double,
    val close: Double,
    val volume: Long?,
)

data class CloudResponse(
    val time: LocalDate,
    val a: Double?,
    val b: Double?,
)

// 발표 때 저장한 값. 봉과 같은 날짜 순서이고 그날 발표가 없으면 그 칸은 모두 null
data class StoredResponse(
    val source: List<HitRateMode?>,
    val grade: List<Grade?>,
    val score: List<Double?>,
    val pcrRank: List<Double?>,
    val ivRank: List<Double?>,
    val sentiment: List<Double?>,
    val breadth: List<Double?>,
)

data class ChartResponse(
    @Schema(description = "최근 260봉, 마지막 봉은 최신 공개 발표 기준일")
    val bars: List<BarResponse>,
    @Schema(description = "봉에서 다시 계산한 선. 배열 길이는 bars와 같다")
    val lines: Map<String, Any?>,
    @Schema(description = "마지막 봉 다음 26거래일의 일목 구름")
    val ichimokuFuture: List<CloudResponse>,
    val stored: StoredResponse,
)
