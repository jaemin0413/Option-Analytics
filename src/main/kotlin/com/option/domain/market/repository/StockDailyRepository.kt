package com.option.domain.market.repository

import com.option.domain.market.entity.StockDaily
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import java.time.LocalDate

interface StockDailyRepository : JpaRepository<StockDaily, Long> {
    fun findBySymbolInAndSessionDateBetween(symbols: Collection<String>, from: LocalDate, to: LocalDate): List<StockDaily>

    fun findBySymbolOrderBySessionDate(symbol: String): List<StockDaily>

    fun findBySymbolAndSessionDateGreaterThanEqualOrderBySessionDate(symbol: String, from: LocalDate): List<StockDaily>

    fun findBySymbolAndSessionDate(symbol: String, sessionDate: LocalDate): StockDaily?

    fun findBySymbolAndSessionDateLessThanEqualOrderBySessionDate(symbol: String, sessionDate: LocalDate): List<StockDaily>

    fun findBySymbolAndSessionDateLessThanEqualOrderBySessionDateDesc(
        symbol: String,
        sessionDate: LocalDate,
        pageable: Pageable,
    ): List<StockDaily>

    fun findBySessionDateIn(sessions: Collection<LocalDate>): List<StockDaily>

    @Query("select new com.option.domain.market.repository.FirstBar(s.symbol, min(s.sessionDate)) from StockDaily s group by s.symbol")
    fun findFirstBars(): List<FirstBar>

    @Query("select distinct s.symbol from StockDaily s where s.volumeAdj is null order by s.symbol")
    fun findSymbolsWithoutVolumeAdj(): List<String>
}

data class FirstBar(val symbol: String, val firstDate: LocalDate)
