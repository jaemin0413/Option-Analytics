package com.option.domain.model.repository

import com.option.domain.model.entity.TaScore
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.Repository

// 실채점 행은 판단 기록이 참조해서 고치거나 지우지 않는다. 그래서 JpaRepository 대신 조회만 연다
// 저장은 TaScoreBatchRepository.insertAll로 한다
interface TaScoreRepository : Repository<TaScore, Long> {
    fun findByPublicationIdAndSymbol(publicationId: Long, symbol: String): TaScore?

    fun findByPublicationId(publicationId: Long): List<TaScore>

    // 종목 목록은 jsonb 세 칸이 필요 없어 심볼만 읽는다
    @Query("select t.symbol from TaScore t where t.publicationId = :publicationId")
    fun findSymbols(publicationId: Long): List<String>

    // 공개 전에 TA 행 수가 대상 종목 수와 같은지 본다
    fun countByPublicationId(publicationId: Long): Long

    // 백테스트를 이어서 돌릴 때 그 종목에서 이미 만든 발표를 건너뛴다
    @Query("select t.publicationId from TaScore t where t.symbol = :symbol and t.publicationId in :publicationIds")
    fun findPublicationIds(symbol: String, publicationIds: Collection<Long>): List<Long>
}
