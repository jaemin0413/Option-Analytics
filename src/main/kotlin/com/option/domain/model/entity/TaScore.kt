package com.option.domain.model.entity

import com.option.domain.market.vo.EventType
import com.option.domain.model.calculator.ta.Grade
import com.option.domain.model.calculator.ta.OutsideInputs
import com.option.domain.model.calculator.ta.TaResult
import com.option.domain.model.calculator.ta.TaRules
import com.option.global.common.BaseEntity
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import jakarta.persistence.UniqueConstraint
import org.hibernate.annotations.JdbcTypeCode
import org.hibernate.type.SqlTypes

// 종목별 기술적 분석 점수. 판단 기록이 이 행을 참조하므로 실채점 행은 고치거나 지우지 않는다
// 거르고 세는 값은 열로, 지표 26개 값과 표는 jsonb로 둔다
@Entity
@Table(
    name = "ta_score",
    uniqueConstraints = [UniqueConstraint(name = "uk_ta_score", columnNames = ["publication_id", "symbol"])],
)
class TaScore(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null,

    @Column(name = "publication_id", nullable = false)
    val publicationId: Long,

    @Column(nullable = false)
    val symbol: String,

    // 원점수에 이벤트 계수를 곱한 값
    @Column(nullable = false)
    val score: Double,

    @Column(name = "raw_score", nullable = false)
    val rawScore: Double,

    @Column(nullable = false)
    val factor: Double,

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    val grade: Grade,

    @Column(name = "valid_count", nullable = false)
    val validCount: Int,

    @Column(name = "up_count", nullable = false)
    val upCount: Int,

    @Column(name = "neutral_count", nullable = false)
    val neutralCount: Int,

    @Column(name = "down_count", nullable = false)
    val downCount: Int,

    // 상승 범주와 하락 범주가 둘 이상씩이면 의견 엇갈림
    @Column(nullable = false)
    val split: Boolean,

    @Column(name = "rules_version", nullable = false)
    val rulesVersion: String,

    @Column(name = "calib_version", nullable = false)
    val calibVersion: String,

    // 범주 값은 -1에서 1 사이다. null이 아닌 범주가 그 판단에 참여한 범주다
    val trend: Double?,
    val momentum: Double?,
    val volatility: Double?,
    val volume: Double?,
    val levels: Double?,
    val positioning: Double?,
    val options: Double?,
    val market: Double?,

    // 점수에 계수를 건 일정 종류. 기준일 다음 거래일부터 5거래일 안의 일정이고 없으면 빈 배열
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(columnDefinition = "jsonb", nullable = false)
    val events: List<EventType>,

    // 벽 투표에 쓴 직전 발표. 아래 벽 값은 투표에 넣은 값이고 기준일 수정 단위다
    @Column(name = "wall_publication_id")
    val wallPublicationId: Long?,

    @Column(name = "wall_put")
    val wallPut: Double?,

    @Column(name = "wall_call")
    val wallCall: Double?,

    // 세 칸 모두 키는 TaRules.INDICATORS다
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(columnDefinition = "jsonb", nullable = false)
    val votes: Map<String, Double?>,

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(columnDefinition = "jsonb", nullable = false)
    val values: Map<String, Double?>,

    // 종목 상세의 extra 칸. SMA200, 신호선, 콜벽처럼 값 옆에 같이 보이는 값이다
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(columnDefinition = "jsonb", nullable = false)
    val extras: Map<String, Double?>,
) : BaseEntity() {

    companion object {
        // 엔진 결과를 행 하나로 옮긴다. 벽 값은 투표에 넣은 입력 그대로 남긴다
        // 일정 종류는 호출하는 쪽이 엔진 입력의 거시와 실적 여부를 만든 같은 일정 목록에서 넘긴다
        fun of(
            publicationId: Long,
            symbol: String,
            result: TaResult,
            inputs: OutsideInputs,
            events: List<EventType>,
            wallPublicationId: Long?,
        ): TaScore {
            val categories = result.categories
            val summary = result.summary
            return TaScore(
                publicationId = publicationId,
                symbol = symbol,
                score = summary.score,
                rawScore = summary.raw,
                factor = summary.factor,
                grade = summary.grade,
                validCount = summary.valid,
                upCount = summary.up,
                neutralCount = summary.neutral,
                downCount = summary.down,
                split = summary.split,
                rulesVersion = TaRules.RULES_VERSION,
                calibVersion = TaRules.CALIBRATION_VERSION,
                trend = categories["trend"],
                momentum = categories["momentum"],
                volatility = categories["volatility"],
                volume = categories["volume"],
                levels = categories["levels"],
                positioning = categories["positioning"],
                options = categories["options"],
                market = categories["market"],
                events = events,
                wallPublicationId = wallPublicationId,
                wallPut = inputs.putWall,
                wallCall = inputs.callWall,
                votes = result.votes,
                values = result.values,
                extras = result.extras,
            )
        }
    }
}
