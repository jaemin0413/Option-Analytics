package com.option.domain.journal.entity

import com.option.domain.journal.vo.JournalDirection
import com.option.global.common.BaseEntity
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.time.LocalDate

// 장 열리기 전에 적는 내 판단
@Entity
@Table(name = "journal")
class Journal(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null,

    @Column(name = "user_id", nullable = false)
    val userId: Long,

    @Column(nullable = false)
    val symbol: String,

    @Column(name = "target_session", nullable = false)
    val targetSession: LocalDate,

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    var direction: JournalDirection,

    // 5거래일 뒤 방향. 열이 생기기 전 기록은 HOLD로 채운다
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, columnDefinition = "varchar(255) default 'HOLD'")
    var direction5: JournalDirection,

    @Column(length = 500)
    var memo: String?,

    // 그때 공개 발표. 발표 전에 저장하면 비어 있다가 발표가 나오면 채운다
    @Column(name = "publication_id")
    var publicationId: Long? = null,
) : BaseEntity()
