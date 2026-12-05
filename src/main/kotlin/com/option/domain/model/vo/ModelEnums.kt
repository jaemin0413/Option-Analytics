package com.option.domain.model.vo

enum class PublicationStatus { COMPUTING, COMPUTED, PUBLISHED, BACKFILL }

enum class Horizon { NEXT_DAY, WEEK }

enum class Signal { UP, DOWN, FLAT, ABSTAIN, NO_DATA, POSITIVE, NEGATIVE, IN_RANGE }

enum class IvSource { PROVIDER, BACKFILL }

// CNN 공포 탐욕 구간. 수집한 날은 CNN이 준 글자를 쓰고, 글자가 없는 과거 행은 값에서 구간을 낸다
enum class FearGreedRating {
    EXTREME_FEAR, FEAR, NEUTRAL, GREED, EXTREME_GREED;

    companion object {
        // CNN 글자 "extreme fear" 같은 것을 읽는다. 모르는 글자는 null
        fun fromCnn(text: String?): FearGreedRating? =
            if (text == null) null else entries.find { it.name == text.trim().uppercase().replace(' ', '_') }

        // CNN 경계와 같다. 25 미만 극단 공포, 45 미만 공포, 55 미만 중립, 75 미만 탐욕, 나머지 극단 탐욕. 경계값은 위 구간
        fun of(value: Double): FearGreedRating = when {
            value < 25 -> EXTREME_FEAR
            value < 45 -> FEAR
            value < 55 -> NEUTRAL
            value < 75 -> GREED
            else -> EXTREME_GREED
        }
    }
}

object ModelVersions {
    const val EXPECTED_MOVE = "em-v1"
    const val GEX = "gex-v1"
    const val PCR = "pcr-v1"
    const val SENTIMENT = "sent-v1"
    const val MAXPAIN_PULL = "maxpain-pull-v1"
    const val PCR_CONTRARIAN = "pcr-contrarian-v1"
    const val IV_BACKFILL = "iv-backfill-v1"

    val LIVE = listOf(EXPECTED_MOVE, GEX, PCR, SENTIMENT, MAXPAIN_PULL, PCR_CONTRARIAN).joinToString(",")
    val BACKFILL = listOf(IV_BACKFILL, EXPECTED_MOVE, PCR, PCR_CONTRARIAN).joinToString(",")
}

object ScoreSubjects {
    const val ALWAYS_UP = "baseline-always-up"
    const val PREV_DIRECTION = "baseline-prev-direction"
    const val EXPECTED_MOVE = "em-range"
    const val RV_RANGE = "rv-range"
    const val MAXPAIN = "maxpain"
    const val MAXPAIN_BASE_SPOT = "maxpain-base-spot"
    const val MAXPAIN_BASE_STRIKE = "maxpain-base-strike"
    const val GEX_REGIME = "gex-regime"
    const val JOURNAL = "journal"
}
