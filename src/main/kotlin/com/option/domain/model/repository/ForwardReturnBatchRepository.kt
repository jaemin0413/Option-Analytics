package com.option.domain.model.repository

import com.option.domain.model.entity.ForwardReturn
import com.option.global.common.setDoubleOrNull
import com.option.global.common.setInstant
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import java.time.Clock
import java.time.LocalDate

// 수익률은 종목 x 거래일이라 jpa의 saveAll 대신 한 번에 모아서 보낸다
// 다시 계산할 때는 다른 적재처럼 upsert 대신 지우고 넣는다. 지우기와 넣기는 호출하는 쪽이 한 트랜잭션으로 묶는다
// 컬럼 추가 시 ForwardReturn과 이 SQL을 같이 수정
@Repository
class ForwardReturnBatchRepository(
    private val jdbcTemplate: JdbcTemplate,
    private val clock: Clock,
) {
    fun insertAll(rows: List<ForwardReturn>) {
        if (rows.isEmpty()) return
        val now = clock.instant()
        jdbcTemplate.batchUpdate(SQL, rows, 1000) { ps, r ->
            var i = 0
            ps.setString(++i, r.symbol)
            ps.setObject(++i, r.baseSession)
            ps.setDoubleOrNull(++i, r.r1)
            ps.setDoubleOrNull(++i, r.r5)
            ps.setDoubleOrNull(++i, r.r20)
            ps.setInstant(++i, now)
            ps.setInstant(++i, now)
        }
    }

    // 다시 쌓기 시작할 날. 행이 없거나 기준일 이전 일봉이 수익률에 빠져 있으면 null(전 기간 재계산)을 돌려준다
    fun findRebuildFrom(symbol: String): LocalDate? =
        jdbcTemplate.queryForList(
            """
            with fr as (
                select count(*) as cnt,
                       coalesce(min(base_session) filter (where r20 is null), max(base_session) + 1) as from_date
                from forward_return
                where symbol = ?
            )
            select case
                when fr.cnt = 0 then null
                when exists (
                    select 1 from stock_daily sd
                    where sd.symbol = ?
                      and sd.session_date < fr.from_date
                      and not exists (
                          select 1 from forward_return existing
                          where existing.symbol = sd.symbol and existing.base_session = sd.session_date
                      )
                ) then null
                else fr.from_date
            end
            from fr
            """,
            java.sql.Date::class.java,
            symbol,
            symbol,
        ).firstOrNull()?.toLocalDate()

    // 분할로 수정 종가가 바뀐 종목을 처음부터 다시 쌓을 때
    fun deleteBySymbol(symbol: String): Int =
        jdbcTemplate.update("delete from forward_return where symbol = ?", symbol)

    // 아직 20거래일이 안 지나 빈 칸이 남은 최근 기준일을 다시 쌓을 때
    fun deleteBySymbolFrom(symbol: String, from: LocalDate): Int =
        jdbcTemplate.update("delete from forward_return where symbol = ? and base_session >= ?", symbol, from)

    companion object {
        private const val SQL = """
            insert into forward_return (symbol, base_session, r1, r5, r20, created_at, updated_at)
            values (?, ?, ?, ?, ?, ?, ?)
        """
    }
}
