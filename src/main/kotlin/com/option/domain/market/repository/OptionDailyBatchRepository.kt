package com.option.domain.market.repository

import com.option.domain.market.entity.OptionDaily
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import java.sql.PreparedStatement
import java.sql.Types
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

// 데이터 수집시 jpa의 saveAll 대신 한 번에 모아서 보내는 용도
@Repository
class OptionDailyBatchRepository(
    private val jdbcTemplate: JdbcTemplate,
    private val clock: Clock,
) {

    fun insertAll(rows: List<OptionDaily>) {
        insert(SQL, rows)
    }

    fun insertSnapshots(rows: List<OptionDaily>): Int = insert(SNAPSHOT_SQL, rows).sumOf { it.sum() }

    fun insertContracts(rows: List<OptionDaily>): Int = insert(CONTRACT_SQL, rows).sumOf { it.sum() }

    private fun insert(sql: String, rows: List<OptionDaily>): Array<IntArray> {
        if (rows.isEmpty()) return emptyArray()
        val now = clock.instant()
        return jdbcTemplate.batchUpdate(sql, rows, 1000) { ps, r ->
            var i = 0
            ps.setString(++i, r.contractSymbol)
            ps.setString(++i, r.underlying)
            ps.setObject(++i, r.expirationDate)
            ps.setDouble(++i, r.strike)
            ps.setString(++i, r.optionType.name)
            ps.setObject(++i, r.sessionDate)
            ps.setString(++i, r.provider)
            ps.setString(++i, r.feed)
            ps.setTs(++i, r.receivedAt)
            ps.setDate(++i, r.barDate)
            ps.setDbl(++i, r.openPrice)
            ps.setDbl(++i, r.highPrice)
            ps.setDbl(++i, r.lowPrice)
            ps.setDbl(++i, r.closePrice)
            ps.setLng(++i, r.volume)
            ps.setLng(++i, r.tradeCount)
            ps.setDbl(++i, r.vwap)
            ps.setDbl(++i, r.bid)
            ps.setDbl(++i, r.ask)
            ps.setDbl(++i, r.lastPrice)
            ps.setDbl(++i, r.impliedVol)
            ps.setDbl(++i, r.delta)
            ps.setDbl(++i, r.gamma)
            ps.setDbl(++i, r.theta)
            ps.setDbl(++i, r.vega)
            ps.setDbl(++i, r.rho)
            ps.setTs(++i, r.priceAsOf)
            ps.setLng(++i, r.openInterest)
            ps.setDate(++i, r.oiAsOfDate)
            if (r.oiDelayDays == null) ps.setNull(++i, Types.INTEGER) else ps.setInt(++i, r.oiDelayDays!!)
            ps.setTs(++i, now)
            ps.setTs(++i, now)
        }
    }

    private fun PreparedStatement.setDbl(i: Int, v: Double?) = if (v == null) setNull(i, Types.DOUBLE) else setDouble(i, v)
    private fun PreparedStatement.setLng(i: Int, v: Long?) = if (v == null) setNull(i, Types.BIGINT) else setLong(i, v)
    private fun PreparedStatement.setDate(i: Int, v: java.time.LocalDate?) = if (v == null) setNull(i, Types.DATE) else setObject(i, v)
    private fun PreparedStatement.setTs(i: Int, v: Instant?) =
        if (v == null) setNull(i, Types.TIMESTAMP_WITH_TIMEZONE) else setObject(i, v.atOffset(ZoneOffset.UTC))

    companion object {
        private const val SQL = """
            insert into option_daily (
                contract_symbol, underlying, expiration_date, strike, option_type, session_date, provider, feed, received_at,
                bar_date, open_price, high_price, low_price, close_price, volume, trade_count, vwap, bid, ask, last_price,
                implied_vol, delta, gamma, theta, vega, rho, price_as_of, open_interest, oi_as_of_date, oi_delay_days,
                created_at, updated_at
            ) values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """

        private const val SNAPSHOT_SQL = SQL + """
            on conflict (session_date, feed, underlying, contract_symbol) do update set
                bar_date = excluded.bar_date, open_price = excluded.open_price, high_price = excluded.high_price,
                low_price = excluded.low_price, close_price = excluded.close_price, volume = excluded.volume,
                trade_count = excluded.trade_count, vwap = excluded.vwap, bid = excluded.bid, ask = excluded.ask,
                last_price = excluded.last_price, implied_vol = excluded.implied_vol, delta = excluded.delta,
                gamma = excluded.gamma, theta = excluded.theta, vega = excluded.vega, rho = excluded.rho,
                price_as_of = excluded.price_as_of, updated_at = excluded.updated_at
            where option_daily.price_as_of is null
        """

        private const val CONTRACT_SQL = SQL + """
            on conflict (session_date, feed, underlying, contract_symbol) do update set
                open_interest = excluded.open_interest, oi_as_of_date = excluded.oi_as_of_date,
                oi_delay_days = excluded.oi_delay_days, updated_at = excluded.updated_at
            where excluded.open_interest is not null
              and (option_daily.open_interest is null or option_daily.oi_as_of_date is null
                   or excluded.oi_as_of_date > option_daily.oi_as_of_date)
        """
    }
}
