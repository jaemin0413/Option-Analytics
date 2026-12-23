package com.option.domain.market.vo

import com.option.global.properties.UniverseProperties
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class EtfNamesTest {
    @Test
    fun `한글 이름 표는 기타 ETF 설정과 일치하고 비거나 겹치는 이름이 없다`() {
        assertThat(EtfNames.OTHER_ETF_NAMES.keys).containsExactlyInAnyOrderElementsOf(UniverseProperties().otherEtfs)
        assertThat(EtfNames.OTHER_ETF_NAMES.values).noneMatch { it.isBlank() }.doesNotHaveDuplicates()
    }

    @Test
    fun `기타 ETF는 한글 이름이고 나머지는 저장한 이름이다`() {
        assertThat(EtfNames.displayName("GLD", null)).isEqualTo("금 ETF")
        assertThat(EtfNames.displayName("GLD", "SPDR Gold Shares")).isEqualTo("금 ETF")
        listOf("AAPL", "SPY", "XLK").forEach { assertThat(EtfNames.displayName(it, "$it name")).isEqualTo("$it name") }
        assertThat(EtfNames.displayName("SPY", null)).isNull()
    }
}
