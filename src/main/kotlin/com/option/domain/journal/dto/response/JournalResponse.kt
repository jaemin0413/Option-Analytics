package com.option.domain.journal.dto.response

import com.option.domain.journal.vo.JournalDirection
import io.swagger.v3.oas.annotations.media.Schema
import java.time.LocalDate

data class JournalResponse(
    val symbol: String,
    val targetSession: LocalDate,
    val targetSession5: LocalDate?,
    val direction: JournalDirection,
    val direction5: JournalDirection,
    val memo: String?,
    @Schema(description = "다음 거래일 등락, 퍼센트. 채점 전이면 null")
    val actualReturn: Double?,
    @Schema(description = "5거래일 뒤 등락, 퍼센트. 채점 전이면 null")
    val actualReturn5: Double?,
    @Schema(description = "맞음 여부. 채점 전이거나 HOLD면 null")
    val hit: Boolean?,
    val hit5: Boolean?,
    @Schema(description = "그때 공개 발표의 점수. 발표 전에 저장했으면 null")
    val appJudgment: AppJudgmentResponse?,
)

data class JournalListResponse(
    @Schema(description = "지금 기록할 수 있는 세션. 열린 세션이 없으면 null")
    val targetSession: LocalDate?,
    val targetSession5: LocalDate?,
    @Schema(description = "직전 세션이 장 시작으로 마감됐는데 다음 발표가 아직 없을 때 그 세션")
    val closedSession: LocalDate?,
    val entries: List<JournalResponse>,
)
