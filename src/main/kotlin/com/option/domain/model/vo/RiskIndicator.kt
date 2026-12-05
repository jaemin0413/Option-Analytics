package com.option.domain.model.vo

import java.time.LocalDate

// 위험도 지표 하나. 시리즈마다 공개 날짜가 달라서 기준일을 같이 둔다. 참고 지표는 점수에 안 넣어서 단계가 없다
data class RiskIndicator(
    val id: String,
    val value: Double?,
    val stage: Int?,
    val date: LocalDate?,
)
