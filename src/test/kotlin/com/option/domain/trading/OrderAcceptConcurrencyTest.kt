package com.option.domain.trading

import com.option.domain.trading.dto.OrderAcceptOutcome.Result
import com.option.domain.trading.dto.OrderCommand
import com.option.domain.trading.engine.EngineResult
import com.option.global.apiPayLoad.error.TradingErrorCode
import com.option.global.apiPayLoad.exception.BusinessException
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.random.Random

class OrderAcceptConcurrencyTest : TradingTestSupport() {
    private fun <T> concurrently(vararg tasks: () -> T): List<T> {
        val pool = Executors.newFixedThreadPool(tasks.size)
        try {
            val start = CyclicBarrier(tasks.size)
            return tasks.map { task -> pool.submit<T> { start.await(); task() } }.map { it.get(90, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `batchUpdate는 조건부 UPDATE마다 0 또는 1을 돌려준다`() {
        account(1, 2, cash = 100)

        val counts = inTx {
            jdbc.batchUpdate(
                "UPDATE trading_account SET cash_available = cash_available - ? WHERE account_id = ? AND cash_available >= ?",
                listOf(arrayOf<Any>(80L, 1L, 80L), arrayOf<Any>(50L, 1L, 50L), arrayOf<Any>(20L, 1L, 20L), arrayOf<Any>(10L, 9L, 10L)),
            )
        }

        assertThat(counts.toList()).containsExactly(1, 0, 1, 0)
    }

    @Test
    fun `50건 혼합 배치는 부족한 3건만 거절하고 나머지는 되돌리지 않는다`() {
        account(1, 2, 3, 4, 5)
        // 매도용 보유를 정상 체결로 만든다
        accept(buy(1, 1_000), buy(2, 1_000))
        bar("AAA", T0.plusSeconds(60), "10")
        engine.fill(T0.plusSeconds(600))
        account(6, cash = 10_000)

        val good = (0 until 42).map { buy((it % 5 + 1).toLong(), 1_000) } +
            listOf(sell(1, "0.5"), sell(1, "0.5"), sell(2, "1"))
        // 잔고 100달러에 80, 50, 20: 50만 거절
        val mixed = listOf(buy(6, 8_000), buy(6, 5_000), buy(6, 2_000))
        val bad = listOf(buy(3, 10_000_000), sell(3, "1"))
        val batch = (good + mixed + bad).toTypedArray()
        assertThat(batch).hasSize(50)

        val outcomes = accept(*batch)

        assertThat(outcomes.map { it.result }).containsOnly(Result.CREATED)
        val statuses = outcomes.groupingBy { it.order!!.status.name }.eachCount()
        assertThat(statuses).isEqualTo(mapOf("OPEN" to 47, "REJECTED" to 3))
        assertThat(outcomes[batch.indexOf(mixed[1])].order!!.rejectReason!!.name).isEqualTo("INSUFFICIENT_CASH")
        assertThat(outcomes.mapNotNull { it.order!!.rejectReason?.name }.groupingBy { it }.eachCount())
            .isEqualTo(mapOf("INSUFFICIENT_CASH" to 2, "INSUFFICIENT_POSITION" to 1))
        assertThat(count("trade_order WHERE status = 'OPEN'")).isEqualTo(47)
        assertThat(count("cash_ledger WHERE event_type = 'RESERVE' AND order_id > 2")).isEqualTo(44)
        // 반환한 뷰가 저장된 행과 같다
        outcomes.map { it.order!! }.forEach {
            assertThat(repository.findOrder(it.accountId, it.clientOrderId)).isEqualTo(it)
        }
        assertReconciled()
    }

    @Test
    fun `같은 배치 안의 중복 ID와 계좌 없는 명령`() {
        account(1)
        val id = UUID.randomUUID()
        val first = buy(1, 1_000, id = id)
        val changed = buy(1, 2_000, id = id)
        val missing = buy(99, 1_000)

        val outcomes = accept(first, first, changed, missing)

        assertThat(outcomes.map { it.result })
            .containsExactly(Result.CREATED, Result.DUPLICATE, Result.CONFLICT, Result.ACCOUNT_NOT_FOUND)
        assertThat(count("trade_order")).isEqualTo(1)
        // 저장된 뒤에는 해시가 맞는 쪽이 DUPLICATE, 도착 순서와 상관없다
        val again = accept(changed, first)
        assertThat(again.map { it.result }).containsExactly(Result.CONFLICT, Result.DUPLICATE)
        assertReconciled()
    }

    @Test
    fun `두 커넥션이 같은 주문을 동시에 보내면 하나만 저장한다`() {
        account(1)
        repeat(20) {
            val order = buy(1, 100)
            val results = concurrently({ accept(order) }, { accept(order) }).map { it.single().result }
            assertThat(results).containsExactlyInAnyOrder(Result.CREATED, Result.DUPLICATE)
        }
        assertThat(count("trade_order")).isEqualTo(20)
        assertReconciled()
    }

    @Test
    fun `두 커넥션이 접수 취소 체결을 섞어도 데드락이 없고 정산이 맞는다`() {
        val accounts = (1L..6L).toList()
        account(*accounts.toLongArray(), cash = 1_000_000)
        accept(*accounts.flatMap { listOf(buy(it, 100_000, "AAA"), buy(it, 100_000, "BBB")) }.toTypedArray())
        bar("AAA", T0.plusSeconds(60), "10")
        bar("BBB", T0.plusSeconds(60), "20")
        engine.fill(T0.plusSeconds(600))

        fun worker(seed: Int): () -> List<EngineResult> = {
            val random = Random(seed)
            (1..60).map {
                val batch: List<OrderCommand> = accounts.shuffled(random).flatMap { id ->
                    val symbol = if (random.nextBoolean()) "AAA" else "BBB"
                    listOf(
                        buy(id, random.nextLong(100, 2_000), symbol),
                        sell(id, "0.01", if (random.nextBoolean()) "AAA" else "BBB"),
                    )
                }.shuffled(random)
                accept(*batch.toTypedArray())
                batch.shuffled(random).take(3).forEach { command ->
                    try {
                        inTx { repository.cancelOrder(command.accountId, command.clientOrderId, { T0 }) { T0.plusSeconds(60) } }
                    } catch (e: BusinessException) {
                        // 상대 워커가 먼저 체결했거나 거절된 주문만 허용한다
                        if (e.errorCode != TradingErrorCode.ORDER_NOT_CANCELLABLE) throw e
                    }
                }
                engine.fill(T0.plusSeconds(600))
            }
        }

        // 데드락(40P01)은 accept와 cancel에서는 예외로, 체결에서는 실패 계좌로 드러난다
        val results = concurrently(worker(1), worker(2)).flatten()

        assertThat(results.flatMap { it.failedAccountIds }).isEmpty()
        assertThat(count("trade_order WHERE status = 'CANCELLED'")).isPositive()
        assertThat(count("trade_order WHERE status = 'FILLED' AND side = 'SELL'")).isPositive()
        engine.fill(T0.plusSeconds(600))
        assertThat(count("trade_order WHERE status = 'OPEN'")).isZero()
        assertReconciled()
    }
}
