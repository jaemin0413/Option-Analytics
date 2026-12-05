package com.option.domain.model.repository

import com.option.domain.model.entity.MarketRisk
import org.springframework.data.jpa.repository.JpaRepository

// 발표마다 한 행이라 jpa로 저장한다
interface MarketRiskRepository : JpaRepository<MarketRisk, Long> {
    fun findByPublicationId(publicationId: Long): MarketRisk?
}
