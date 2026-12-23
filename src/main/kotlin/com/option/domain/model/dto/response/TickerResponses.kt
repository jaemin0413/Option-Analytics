package com.option.domain.model.dto.response

import com.option.domain.market.entity.Instrument
import com.option.domain.market.vo.EtfNames
import com.option.domain.market.vo.SymbolGroup
import com.option.domain.model.calculator.ta.Grade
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
    @Schema(description = "strikes를 센 이번 주 만기. 주간 만기가 없으면 null")
    val strikesExpiry: LocalDate?,
    @Schema(description = "행사가 내림차순. 현재가 ±2σ 안과 풋 벽, 콜 벽, 맥스페인 행사가")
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
