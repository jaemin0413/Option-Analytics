package com.option.domain.journal.repository

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import java.sql.Date
import java.time.LocalDate

// 기준일 종가에서 1거래일, 5거래일 뒤까지의 수익률. 비율이다
data class JournalReturns(
    val r1: Double?,
    val r5: Double?,
)

@Repository
class JournalResultQueryRepository(
    private val jdbcTemplate: JdbcTemplate,
) {
    // 종목과 기준일 쌍마다 수익률 표에서 읽는다. 맞음 여부는 저장하지 않고 조회할 때 계산한다
    fun find(keys: Collection<Pair<String, LocalDate>>): Map<Pair<String, LocalDate>, JournalReturns> {
        if (keys.isEmpty()) return emptyMap()
        val rows = jdbcTemplate.query(
            "SELECT symbol, base_session, r1, r5 FROM forward_return WHERE (symbol, base_session) IN (${keys.joinToString { "(?, ?)" }})",
            { rs, _ ->
                (rs.getString("symbol") to rs.getDate("base_session").toLocalDate()) to
                    JournalReturns(rs.getObject("r1") as Double?, rs.getObject("r5") as Double?)
            },
            *keys.flatMap { listOf(it.first, Date.valueOf(it.second)) }.toTypedArray(),
        )
        return rows.toMap()
    }
}
