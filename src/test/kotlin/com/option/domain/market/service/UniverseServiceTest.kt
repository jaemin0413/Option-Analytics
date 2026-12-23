package com.option.domain.market.service

import com.option.domain.market.entity.Instrument
import com.option.domain.market.repository.InstrumentRepository
import com.option.domain.market.vo.SymbolGroup
import com.option.support.IntegrationTest
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate

class UniverseServiceTest : IntegrationTest() {
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var instruments: InstrumentRepository
    @Autowired lateinit var universeService: UniverseService

    @Test
    fun `ETF 시드는 기타 ETF에 한글 이름을 넣고 이름 없던 행도 채운다`() {
        jdbc.execute("TRUNCATE instrument RESTART IDENTITY CASCADE")
        instruments.save(Instrument(symbol = "GLD", name = null, symbolGroup = SymbolGroup.OTHER_ETF, inSp500 = false, asOfDate = null))

        universeService.seedEtfs()

        val saved = instruments.findAll().associate { it.symbol to it.name }
        assertThat(saved["GLD"]).isEqualTo("금 ETF")
        assertThat(saved["SOXX"]).isEqualTo("아이셰어즈 반도체 ETF")
        assertThat(saved).containsEntry("SPY", null).containsEntry("XLK", null)
    }

    @Test
    fun `ETF 시드는 다른 이름이 저장된 행을 한글 이름으로 바꾸고 두 번 돌려도 같다`() {
        jdbc.execute("TRUNCATE instrument RESTART IDENTITY CASCADE")
        instruments.save(Instrument(symbol = "SOXX", name = "iShares Semiconductor ETF", symbolGroup = SymbolGroup.OTHER_ETF, inSp500 = false, asOfDate = null))

        universeService.seedEtfs()
        val first = instruments.findAll().map { it.symbol to it.name }
        universeService.seedEtfs()

        assertThat(first).contains("SOXX" to "아이셰어즈 반도체 ETF")
        assertThat(instruments.findAll().map { it.symbol to it.name }).containsExactlyInAnyOrderElementsOf(first)
    }
}
