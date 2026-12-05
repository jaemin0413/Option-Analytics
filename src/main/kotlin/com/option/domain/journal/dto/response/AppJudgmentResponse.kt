package com.option.domain.journal.dto.response

import com.option.domain.market.vo.EventType
import com.option.domain.model.entity.Publication
import com.option.domain.model.entity.TaScore
import java.time.LocalDate

data class CategoryValue(
    val id: String,
    val value: Double?,
)

// 그때 공개된 발표의 점수 행을 읽은 값
data class AppJudgmentResponse(
    val publicationId: Long,
    val baseSession: LocalDate,
    val modelVersion: String,
    val grade: String,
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
    val categories: List<CategoryValue>,
) {
    companion object {
        fun of(publication: Publication, row: TaScore) = AppJudgmentResponse(
            publicationId = publication.publicationId!!,
            baseSession = publication.sessionDate,
            modelVersion = publication.modelVersion,
            grade = row.grade.name,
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
            categories = listOf(
                CategoryValue("trend", row.trend),
                CategoryValue("momentum", row.momentum),
                CategoryValue("volatility", row.volatility),
                CategoryValue("volume", row.volume),
                CategoryValue("levels", row.levels),
                CategoryValue("positioning", row.positioning),
                CategoryValue("options", row.options),
                CategoryValue("market", row.market),
            ),
        )
    }
}
