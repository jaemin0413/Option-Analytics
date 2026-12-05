package com.option.domain.model.entity

import com.option.global.common.BaseEntity
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import jakarta.persistence.UniqueConstraint
import java.time.LocalDate

// 기준일 수정 종가에서 1, 5, 20거래일 뒤 수정 종가까지의 수익률. 0.01이 1%다
// 맞음과 빗나감은 저장하지 않고 조회할 때 점수 행과 조인해서 낸다
@Entity
@Table(
    name = "forward_return",
    uniqueConstraints = [UniqueConstraint(name = "uk_forward_return", columnNames = ["symbol", "base_session"])],
)
class ForwardReturn(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null,

    @Column(nullable = false)
    val symbol: String,

    @Column(name = "base_session", nullable = false)
    val baseSession: LocalDate,

    // 그 거래일이 아직 안 왔으면 null
    val r1: Double?,
    val r5: Double?,
    val r20: Double?,
) : BaseEntity()
