package com.option.domain.model.service

import com.option.domain.model.vo.RiskIndicator
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.LocalDate

class PublishWallTest {
    private val friday = LocalDate.of(2026, 11, 6)

    @Test
    fun `직전 발표 벽은 주간 만기가 같고 분할일이 아닐 때만 쓴다`() {
        assertThat(PublishService.sameWallUnit(friday, friday, 1.0, 0.99)).describedAs("배당 정도의 차이는 그대로 쓴다").isTrue()
        assertThat(PublishService.sameWallUnit(friday, friday.plusDays(7), 1.0, 1.0)).describedAs("주간 만기가 바뀜").isFalse()
        assertThat(PublishService.sameWallUnit(null, null, 1.0, 1.0)).describedAs("주간 만기가 없음").isFalse()
        assertThat(PublishService.sameWallUnit(friday, friday, 1.0, 0.5)).describedAs("2대1 분할").isFalse()
    }

    @Test
    fun `참고 지표는 id 목록의 순서가 바뀌어도 자기 값이 붙는다`() {
        val byId = listOf("a", "b", "c").associateWith { RiskIndicator(it, it.first().code.toDouble(), null, null) }
        val ordered = PublishService.inOrder(listOf("c", "a", "b"), byId)
        assertThat(ordered.map { it.id }).containsExactly("c", "a", "b")
        assertThat(ordered.map { it.value }).containsExactly(99.0, 97.0, 98.0)
    }
}
