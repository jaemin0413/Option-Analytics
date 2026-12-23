package com.option.domain.model.dto.response

import com.option.domain.market.entity.EventCalendar
import com.option.domain.market.entity.Instrument
import com.option.domain.market.util.MarketTime
import com.option.domain.market.util.SessionCalendar
import com.option.domain.market.vo.EtfNames
import com.option.domain.market.vo.EventType
import com.option.domain.market.vo.SymbolGroup
import com.option.domain.model.calculator.RiskCalculator
import com.option.domain.model.calculator.ta.Grade
import com.option.domain.model.calculator.ta.TaRules
import com.option.domain.model.calculator.ta.TaScoreCalculator
import com.option.domain.model.entity.MarketRisk
import com.option.domain.model.entity.Publication
import com.option.domain.model.entity.TaScore
import com.option.domain.model.service.PublishService
import com.option.domain.model.vo.FearGreedRating
import com.option.domain.model.vo.ResultOutcome
import com.option.domain.model.vo.RiskIndicator
import io.swagger.v3.oas.annotations.media.Schema
import java.time.Instant
import java.time.LocalDate

data class PublicationResponse(
    val publicationId: Long,
    val baseSession: LocalDate,
    @Schema(description = "다음 거래일. 달력에 없으면 null")
    val targetSession: LocalDate?,
    @Schema(description = "기준일에서 5거래일 뒤")
    val targetSession5: LocalDate?,
    val publishedAt: Instant?,
    @Schema(description = "다음 발표 예정 시각")
    val nextPublishAt: Instant?,
    val modelVersion: String,
) {
    companion object {
        // 다음 발표는 다음 거래일이 기준일이라 그다음 거래일 21시 KST에 나온다
        fun of(publication: Publication, calendar: SessionCalendar): PublicationResponse {
            val window = TaScoreCalculator.eventWindow(calendar, publication.sessionDate)
            val target = window.firstOrNull()
            val nextDay = if (target == null) null else calendar.next(target)
            val nextPublishAt = if (nextDay == null) null else nextDay.atTime(PublishService.PUBLISH_TIME).atZone(MarketTime.KST).toInstant()
            return PublicationResponse(
                publicationId = publication.publicationId!!,
                baseSession = publication.sessionDate,
                targetSession = target,
                targetSession5 = window.getOrNull(4),
                publishedAt = publication.publishedAt,
                nextPublishAt = nextPublishAt,
                modelVersion = publication.modelVersion,
            )
        }
    }
}

data class CategoryResponse(
    val id: String,
    val value: Double?,
) {
    companion object {
        // TaRules.CATEGORIES 순서의 값에 이름을 붙인다
        fun of(values: List<Double?>): List<CategoryResponse> = TaRules.CATEGORIES.zip(values, ::CategoryResponse)

        // 범주 8개를 TaRules.CATEGORIES 순서로
        fun of(row: TaScore): List<CategoryResponse> = listOf(
            CategoryResponse("trend", row.trend),
            CategoryResponse("momentum", row.momentum),
            CategoryResponse("volatility", row.volatility),
            CategoryResponse("volume", row.volume),
            CategoryResponse("levels", row.levels),
            CategoryResponse("positioning", row.positioning),
            CategoryResponse("options", row.options),
            CategoryResponse("market", row.market),
        )
    }
}

// TA 점수 행 한 줄과 종목 정보. 오늘 시장 카드와 종목 상세가 같은 모양이다
data class SummaryResponse(
    val symbol: String,
    val name: String?,
    val group: SymbolGroup,
    val close: Double?,
    val grade: Grade,
    val score: Double,
    val raw: Double,
    val factor: Double,
    val valid: Int,
    val up: Int,
    val neutral: Int,
    val down: Int,
    val split: Boolean,
    val calibration: String,
    val events: List<EventType>,
    val categories: List<CategoryResponse>,
) {
    companion object {
        fun of(row: TaScore, instrument: Instrument, close: Double?) = SummaryResponse(
            symbol = row.symbol,
            name = EtfNames.displayName(instrument),
            group = instrument.symbolGroup,
            close = close,
            grade = row.grade,
            score = row.score,
            raw = row.rawScore,
            factor = row.factor,
            valid = row.validCount,
            up = row.upCount,
            neutral = row.neutralCount,
            down = row.downCount,
            split = row.split,
            calibration = row.calibVersion,
            events = row.events,
            categories = CategoryResponse.of(row),
        )
    }
}

data class JudgedResponse(
    val grade: Grade,
    val score: Double,
    val categories: List<CategoryResponse>,
) {
    companion object {
        fun of(row: TaScore) = JudgedResponse(row.grade, row.score, CategoryResponse.of(row))
    }
}

data class GradeChangeResponse(
    val symbol: String,
    val name: String?,
    val group: SymbolGroup,
    val prior: JudgedResponse,
    val current: JudgedResponse,
) {
    companion object {
        fun of(instrument: Instrument, prior: TaScore, current: TaScore) =
            GradeChangeResponse(instrument.symbol, EtfNames.displayName(instrument), instrument.symbolGroup, JudgedResponse.of(prior), JudgedResponse.of(current))
    }
}

data class ResultResponse(
    val horizon: Int,
    val baseSession: LocalDate,
    val targetSession: LocalDate,
    val grade: Grade,
    val score: Double,
    @Schema(description = "실제 등락, 퍼센트")
    val actualReturn: Double,
    val outcome: ResultOutcome,
)

data class SentimentResponse(
    val value: Double,
    val date: LocalDate,
    val rating: FearGreedRating,
)

data class BreadthResponse(
    @Schema(description = "SMA50 위 종목 비율, 퍼센트")
    val value: Double,
    val above: Int,
    val available: Int,
    val date: LocalDate,
)

data class EventResponse(
    val date: LocalDate,
    val type: EventType,
    val symbol: String?,
    val title: String?,
) {
    companion object {
        fun from(event: EventCalendar): EventResponse {
            // 시장 전체 일정은 symbol이 빈 문자열이라 응답에서는 null로 바꾼다.
            val symbol = if (event.symbol.isEmpty()) null else event.symbol
            return EventResponse(event.eventDate, event.eventType, symbol, event.title)
        }
    }
}

data class RiskGroupResponse(
    val score: Double,
    val stage: Int,
)

data class RiskGroupsResponse(
    val volatility: RiskGroupResponse?,
    val credit: RiskGroupResponse?,
)

data class RiskReferenceResponse(
    val id: String,
    val value: Double?,
    val date: LocalDate?,
)

data class RiskResponse(
    val date: LocalDate,
    val version: String,
    @Schema(description = "0 낮음, 1 보통, 2 높음, 3 매우 높음. 자료 없음이면 null")
    val stage: Int?,
    val score: Double?,
    val groups: RiskGroupsResponse,
    val indicators: List<RiskIndicator>,
    val reference: List<RiskReferenceResponse>,
) {
    companion object {
        // 종합 단계는 저장한 값 그대로, 묶음 단계는 종합과 같은 경계로 조회 때 낸다
        fun of(risk: MarketRisk?, date: LocalDate): RiskResponse {
            // 위험도 행이 없는 발표는 지표 15개를 값 null로 채워 자료 없음 줄을 그리게 한다
            if (risk == null) {
                val scored = RiskCalculator.SCORED_IDS.map { RiskIndicator(it, null, null, null) }
                val reference = RiskCalculator.REFERENCE_IDS.map { RiskReferenceResponse(it, null, null) }
                return RiskResponse(date, RiskCalculator.VERSION, null, null, RiskGroupsResponse(null, null), scored, reference)
            }
            return RiskResponse(
                date = date,
                version = risk.version,
                stage = risk.level?.ordinal,
                score = risk.score,
                groups = RiskGroupsResponse(group(risk.volatility), group(risk.credit)),
                indicators = risk.indicators,
                reference = risk.reference.map { RiskReferenceResponse(it.id, it.value, it.date) },
            )
        }

        private fun group(score: Double?): RiskGroupResponse? {
            val level = RiskCalculator.level(score)
            if (score == null || level == null) return null
            return RiskGroupResponse(score, level.ordinal)
        }
    }
}

data class DashboardResponse(
    val publication: PublicationResponse,
    @Schema(description = "SPY, QQQ, IWM, DIA. SPY가 첫 칸")
    val indices: List<SummaryResponse>,
    val sectors: List<SummaryResponse>,
    @Schema(description = "직전 공개 발표와 등급이 다른 종목, 점수 변화가 큰 순")
    val changes: List<GradeChangeResponse>,
    @Schema(description = "등급 변화가 비교한 직전 공개 발표의 기준일. 없으면 null")
    val changesSince: LocalDate?,
    @Schema(description = "SPY의 가장 최근에 채점된 1일, 5일 판단")
    val results: List<ResultResponse>,
    val sentiment: SentimentResponse?,
    val breadth: BreadthResponse?,
    @Schema(description = "기준일 다음 거래일부터 5거래일 안의 거시 일정")
    val events: List<EventResponse>,
    val risk: RiskResponse,
)
