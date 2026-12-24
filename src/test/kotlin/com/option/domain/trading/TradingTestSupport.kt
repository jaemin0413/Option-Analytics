package com.option.domain.trading

import com.option.domain.trading.dto.OrderAcceptOutcome
import com.option.domain.trading.dto.OrderCommand
import com.option.domain.trading.dto.RequestHasher
import com.option.domain.trading.engine.FillEngine
import com.option.domain.trading.repository.TradingJdbcRepository
import com.option.domain.trading.vo.OrderSide
import com.option.support.IntegrationTest
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

// 2026-12-21 월요일 10:00 ET
val T0: Instant = Instant.parse("2026-12-21T15:00:00Z")

fun buy(accountId: Long, cents: Long, symbol: String = "AAA", at: Instant = T0, id: UUID = UUID.randomUUID()) =
    command(accountId, symbol, OrderSide.BUY, cents, null, at, id)

fun sell(accountId: Long, quantity: String, symbol: String = "AAA", at: Instant = T0, id: UUID = UUID.randomUUID()) =
    command(accountId, symbol, OrderSide.SELL, null, BigDecimal(quantity).setScale(6), at, id)

private fun command(accountId: Long, symbol: String, side: OrderSide, cents: Long?, quantity: BigDecimal?, at: Instant, id: UUID) =
    OrderCommand(
        accountId, id, RequestHasher.hash(accountId, symbol, side, cents, quantity), symbol, side, cents, quantity,
        // 금액 매수와 수량 매도는 요청값이 곧 예약이다
        reservedCents = cents, reservedQuantity = quantity, referencePrice = null, acceptedAt = at, eligibleFrom = at.plusSeconds(60),
    )

abstract class TradingTestSupport : IntegrationTest() {
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var repository: TradingJdbcRepository
    @Autowired lateinit var engine: FillEngine
    @Autowired lateinit var transactionManager: PlatformTransactionManager

    @BeforeEach
    fun cleanTrading() {
        jdbc.execute(
            "TRUNCATE cash_ledger, trade_lot, trade_position, trade_order, trading_account, minute_bar, " +
                "stock_daily, ta_score, publication, market_session, forward_return, trading_symbol_halt RESTART IDENTITY CASCADE",
        )
    }

    fun <T> inTx(work: () -> T): T = TransactionTemplate(transactionManager).execute { work() }!!

    fun accept(vararg commands: OrderCommand): List<OrderAcceptOutcome> = inTx { repository.accept(commands.toList()) }

    fun account(vararg accountIds: Long, cash: Long = 100_000) =
        accountIds.forEach { id -> inTx { repository.createAccount(id, cash) } }

    fun bar(symbol: String, at: Instant, open: String, high: String = open, low: String = open) {
        jdbc.update(
            "INSERT INTO minute_bar (symbol, bar_at, open_price, high_price, low_price, close_price) " +
                "VALUES (?, ?::timestamptz, ?, ?, ?, ?)",
            symbol,
            at.toString(),
            BigDecimal(open),
            BigDecimal(high),
            BigDecimal(low),
            BigDecimal(open),
        )
    }

    fun count(sql: String): Long = jdbc.queryForObject("SELECT COUNT(*) FROM $sql", Long::class.java)!!

    // reconcile.sql의 모든 문장이 0행이어야 한다. 문장마다 바로 위에 `-- R..:` 태그가 있다
    fun assertReconciled() {
        val text = javaClass.getResource("/trading/reconcile.sql")!!.readText()
        val statements = text.split(";").mapNotNull { chunk ->
            val sql = chunk.lines().filterNot { it.trimStart().startsWith("--") }.joinToString("\n").trim()
            if (sql.isEmpty()) null else Regex("(?m)^-- (R\\d(?:-[A-Z])?):").find(chunk)!!.groupValues[1] to sql
        }
        assertThat(statements.map { it.first }).containsExactly("R1-A", "R1-B", "R2", "R3-A", "R3-B", "R3-C", "R3-D", "R4-A", "R4-B")
        val violations = statements.map { (tag, sql) -> tag to jdbc.queryForList(sql) }.filter { it.second.isNotEmpty() }
        assertThat(violations).`as`(violations.joinToString { "${it.first} 위반: ${it.second.take(5)}" }).isEmpty()
    }
}
