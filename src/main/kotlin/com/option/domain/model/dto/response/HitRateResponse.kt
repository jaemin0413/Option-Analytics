package com.option.domain.model.dto.response

import com.option.domain.model.calculator.ta.Grade
import com.option.domain.model.vo.HitRateVerdict
import io.swagger.v3.oas.annotations.media.Schema
import java.time.LocalDate

// 과거 성적 화면 한 장. 적중률과 등락은 퍼센트 숫자 그대로다
@Schema(description = "과거 성적. all = scored + neutral + reference")
data class HitRateResponse(
    @Schema(description = "채점이 끝난 마지막 세션. 표본이 없으면 null")
    val asOf: LocalDate?,
    @Schema(description = "표본의 첫 기준일")
    val since: LocalDate?,
    @Schema(description = "표본의 끝 기준일")
    val until: LocalDate?,
    val calibration: String,
    val tradingDays: Int,
    val verdict: HitRateVerdict,
    val all: Int,
    val scored: Int,
    val hits: Int,
    val neutral: Int,
    @Schema(description = "참고값")
    val reference: Int,
    val rate: Double?,
    @Schema(description = "늘 상승")
    val baseline: Double?,
    @Schema(description = "전일 방향 유지")
    val prior: Double?,
    @Schema(description = "추세 범주만")
    val trend: Double?,
    val ic: Double?,
    @Schema(description = "일정 반영 전 원점수의 순위 상관")
    val rawIc: Double?,
    val directions: DirectionStats,
    val grades: List<GradeStat>,
    val gradeVerdict: HitRateVerdict,
    val quintiles: List<QuintileStat>,
    val categories: List<StatRow>,
    val indicators: List<StatRow>,
    val experiments: List<ExperimentRow>,
    val ranges: RangeStats,
    @Schema(description = "백테스트는 과거 미결제약정이 없어 null")
    val maxPain: DistanceStat?,
)

data class DirectionStats(val up: DirectionStat, val down: DirectionStat)

data class DirectionStat(val count: Int, val hits: Int, val rate: Double?)

@Schema(description = "value는 평균 등락. 중립은 hits와 rate가 null")
data class GradeStat(val id: Grade, val count: Int, val hits: Int?, val rate: Double?, val value: Double?)

data class QuintileStat(val count: Int, val value: Double?)

@Schema(description = "baseline은 그 행이 방향을 낸 날의 늘 상승 비율")
data class StatRow(
    val id: String,
    val count: Int,
    val rate: Double?,
    val baseline: Double?,
    val ic: Double?,
    val unavailable: Boolean,
    val displayOnly: Boolean,
)

data class ExperimentRow(
    val id: String,
    val count: Int,
    val rate: Double?,
    val baseline: Double?,
    val ic: Double?,
    val unavailable: Boolean,
    val displayOnly: Boolean,
    @Schema(description = "표의 SPY 현재값")
    val spyValue: Double?,
)

data class RangeStats(val day: RangeStat, val week: RangeStat)

@Schema(description = "since와 until은 평가한 세션")
data class RangeStat(
    val since: LocalDate?,
    val until: LocalDate?,
    val count: Int,
    val rate: Double?,
    val rvRate: Double?,
    val width: Double?,
    val rvWidth: Double?,
)

data class DistanceStat(
    val since: LocalDate?,
    val until: LocalDate?,
    val count: Int,
    val distance: Double?,
    val closeDistance: Double?,
    val strikeCount: Int,
    val strikeDistance: Double?,
)
