package com.option.domain.market.service

import com.option.domain.market.entity.Instrument
import com.option.domain.market.repository.InstrumentRepository
import com.option.domain.market.vo.EtfNames
import com.option.domain.market.vo.SymbolGroup
import com.option.global.properties.UniverseProperties
import org.springframework.stereotype.Service
import java.time.LocalDate

// 수집 대상 관리
@Service
class UniverseService(
    private val instrumentRepository: InstrumentRepository,
    private val universeProperties: UniverseProperties,
) {
    // 무슨 종목을 수집할지
    fun symbols(): List<String> {
        val only = universeProperties.only.filter { it.isNotBlank() }
        if (only.isNotEmpty()) return only
        return instrumentRepository.findAll()
            .filter { it.inSp500 || it.symbolGroup != SymbolGroup.STOCK }
            .map { it.symbol }
            .sorted()
    }

    // 설정을 통해 주식 종류 분류
    fun groupOf(symbol: String): SymbolGroup = when (symbol) {
        in universeProperties.indexEtfs -> SymbolGroup.INDEX_ETF
        in universeProperties.sectorEtfs -> SymbolGroup.SECTOR_ETF
        in universeProperties.otherEtfs -> SymbolGroup.OTHER_ETF
        else -> SymbolGroup.STOCK
    }

    // snp 500 관리
    fun syncSp500(holdings: Map<String, String>, asOf: LocalDate) {
        val existing = instrumentRepository.findAll().associateBy { it.symbol }
        existing.values.filter { it.inSp500 && it.symbol !in holdings }.forEach { it.inSp500 = false }
        holdings.forEach { (symbol, name) ->
            val instrument = existing[symbol]
            if (instrument == null) {
                instrumentRepository.save(Instrument(symbol = symbol, name = name, symbolGroup = groupOf(symbol), inSp500 = true, asOfDate = asOf))
            } else {
                instrument.inSp500 = true
                instrument.name = name
                instrument.asOfDate = asOf
            }
        }
        instrumentRepository.saveAll(existing.values)
    }

    // 기타 ETF는 한글 이름을 붙인다. 이름 없이 저장돼 있던 행도 여기서 채운다
    fun seedEtfs() {
        val universe = universeProperties
        val existing = instrumentRepository.findAll().associateBy { it.symbol }
        val changed = (universe.indexEtfs + universe.sectorEtfs + universe.otherEtfs).mapNotNull { symbol ->
            val name = EtfNames.otherEtfName(symbol)
            val instrument = existing[symbol]
            when {
                instrument == null -> Instrument(symbol = symbol, name = name, symbolGroup = groupOf(symbol), inSp500 = false, asOfDate = null)
                name != null && instrument.name != name -> instrument.apply { this.name = name }
                else -> null
            }
        }
        instrumentRepository.saveAll(changed)
    }
}
