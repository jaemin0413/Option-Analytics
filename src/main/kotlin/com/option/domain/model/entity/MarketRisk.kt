package com.option.domain.model.entity

import com.option.domain.model.calculator.RiskLevel
import com.option.domain.model.vo.RiskIndicator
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

// 발표마다 시장 전체 위험도 한 행. 방향 점수와는 섞지 않는다
@Entity
@Table(
    name = "market_risk",
    uniqueConstraints = [UniqueConstraint(name = "uk_market_risk", columnNames = ["publication_id"])],
)
class MarketRisk(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null,

    @Column(name = "publication_id", nullable = false)
    val publicationId: Long,

    // 두 묶음 평균이고 0에서 3 사이. 두 묶음이 다 비면 점수와 단계가 null이고 화면은 자료 없음
    val score: Double?,

    @Enumerated(EnumType.STRING)
    val level: RiskLevel?,

    // 묶음마다 지표 단계 평균. 빈 묶음은 null
    val volatility: Double?,
    val credit: Double?,

    @Column(nullable = false)
    val version: String,

    // 점수에 넣는 지표 5개의 값, 단계, 기준일
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(columnDefinition = "jsonb", nullable = false)
    val indicators: List<RiskIndicator>,

    // 보여 주기만 하는 참고 지표 10개의 값과 기준일
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(columnDefinition = "jsonb", nullable = false)
    val reference: List<RiskIndicator>,
) : BaseEntity()
