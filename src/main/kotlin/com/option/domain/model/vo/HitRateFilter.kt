package com.option.domain.model.vo

import com.option.domain.market.vo.SymbolGroup

// 과거 성적 조건 하나. null은 그 조건을 걸지 않은 전체다
data class HitRateFilter(
    val horizon: Int,
    val mode: HitRateMode,
    val group: SymbolGroup?,
    val event: HitRateEvent?,
    val valid: Int?,
    val state: HitRateState?,
)
