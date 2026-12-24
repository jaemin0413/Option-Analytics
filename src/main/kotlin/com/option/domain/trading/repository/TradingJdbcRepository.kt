package com.option.domain.trading.repository

import com.option.domain.trading.dto.AccountResponse
import com.option.domain.trading.dto.OrderAcceptOutcome
import com.option.domain.trading.dto.OrderAcceptOutcome.Result
import com.option.domain.trading.dto.OrderCommand
import com.option.domain.trading.dto.OrderView
import com.option.domain.trading.dto.PositionView
import com.option.domain.trading.vo.LedgerEventType
import com.option.domain.trading.vo.OrderSide
import com.option.domain.trading.vo.OrderStatus
import com.option.domain.trading.vo.OrderType
import com.option.domain.trading.vo.RejectReason
import com.option.domain.trading.vo.SignalType
import com.option.global.apiPayLoad.error.TradingErrorCode
import com.option.global.apiPayLoad.exception.BusinessException
import com.option.global.common.setInstant
import com.option.global.common.setLongOrNull
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.PreparedStatementSetter
import org.springframework.jdbc.core.RowMapper
import org.springframework.stereotype.Repository
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID

internal fun <T : Any> JdbcTemplate.batch(sql: String, items: List<T>, set: PreparedStatement.(T) -> Unit): IntArray =
    if (items.isEmpty()) IntArray(0) else batchUpdate(sql, items, items.size) { ps, item -> ps.set(item) }.single()

// 모든 문장이 정확히 1행을 바꿔야 하는 쓰기
internal fun <T : Any> JdbcTemplate.batchExactlyOne(sql: String, items: List<T>, set: PreparedStatement.(T) -> Unit) {
    val counts = batch(sql, items, set)
    check(counts.size == items.size && counts.all { it == 1 }) { "바뀐 행 수가 예상과 다릅니다: $sql" }
}

internal fun ResultSet.instant(column: String): Instant? = getObject(column, OffsetDateTime::class.java)?.toInstant()

// 락 순서: users → 계좌(account_id) → 보유(account_id, symbol). 계좌 명시 잠금은 FOR NO KEY UPDATE, 탈퇴 삭제만 FOR UPDATE.
@Repository
class TradingJdbcRepository(private val jdbc: JdbcTemplate) {

    // 접수 방식이 공유하는 저장 함수. 반드시 트랜잭션 안에서 부른다
    // 결과는 commands와 같은 순서, 같은 길이다
    fun accept(commands: List<OrderCommand>): List<OrderAcceptOutcome> {
        if (commands.isEmpty()) return emptyList()
        // 같은 (계좌, 주문 ID)가 한 배치에 여럿이면 먼저 온 것만 저장한다
        val firsts = LinkedHashMap<Pair<Long, UUID>, OrderCommand>()
        commands.forEach { firsts.putIfAbsent(it.accountId to it.clientOrderId, it) }

        val ids = insertNew(firsts.values.toList())
        val fresh = firsts.filterKeys { it in ids }.values.toList()
        val existing = findByKeys(firsts.keys.filterNot { it in ids })

        // 정렬이 안정적이라 같은 계좌(종목) 안에서는 도착순이 유지된다
        val buys = fresh.filter { it.side == OrderSide.BUY }.sortedBy { it.accountId }
        val sells = fresh.filter { it.side == OrderSide.SELL }.sortedWith(compareBy({ it.accountId }, { it.symbol }))
        val buyCounts = jdbc.batch(
            "UPDATE trading_account SET cash_available = cash_available - ?, cash_reserved = cash_reserved + ? " +
                "WHERE account_id = ? AND cash_available >= ?",
            buys,
        ) {
            setLong(1, it.reservedCents!!)
            setLong(2, it.reservedCents)
            setLong(3, it.accountId)
            setLong(4, it.reservedCents)
        }
        val sellCounts = jdbc.batch(
            "UPDATE trade_position SET reserved_quantity = reserved_quantity + ? " +
                "WHERE account_id = ? AND symbol = ? AND (quantity - reserved_quantity) >= ?",
            sells,
        ) {
            setBigDecimal(1, it.reservedQuantity!!)
            setLong(2, it.accountId)
            setString(3, it.symbol)
            setBigDecimal(4, it.reservedQuantity)
        }
        check(buyCounts.size == buys.size && sellCounts.size == sells.size) { "batchUpdate 결과 수가 명령 수와 다릅니다" }
        val counts = buys.zip(buyCounts.toList()) + sells.zip(sellCounts.toList())
        // SUCCESS_NO_INFO(-2)가 오면 승인 여부를 알 수 없으므로 전체를 되돌린다
        check(counts.all { (_, count) -> count == 0 || count == 1 }) { "batchUpdate가 행 수를 돌려주지 않았습니다" }
        val approved = counts.filter { it.second == 1 }.map { it.first }
        val rejected = counts.filter { it.second == 0 }.map { it.first }

        jdbc.batchExactlyOne(
            "INSERT INTO cash_ledger (account_id, order_id, event_type, available_delta, reserved_delta) " +
                "VALUES (?, ?, 'RESERVE', ?, ?)",
            approved.filter { it.side == OrderSide.BUY },
        ) {
            setLong(1, it.accountId)
            setLong(2, ids.getValue(it.accountId to it.clientOrderId))
            setLong(3, -it.reservedCents!!)
            setLong(4, it.reservedCents)
        }
        jdbc.batchExactlyOne("UPDATE trade_order SET status = 'REJECTED', reject_reason = ?, closed_at = ? WHERE id = ?", rejected) {
            setString(1, rejectReason(it).name)
            setInstant(2, it.acceptedAt)
            setLong(3, ids.getValue(it.accountId to it.clientOrderId))
        }

        val rejectedKeys = rejected.mapTo(HashSet()) { it.accountId to it.clientOrderId }
        val created = fresh.associate {
            val key = it.accountId to it.clientOrderId
            val isRejected = key in rejectedKeys
            key to OrderView(
                id = ids.getValue(key),
                accountId = it.accountId,
                clientOrderId = it.clientOrderId,
                requestHash = it.requestHash,
                symbol = it.symbol,
                side = it.side,
                amountCents = it.amountCents,
                quantity = it.quantity,
                status = if (isRejected) OrderStatus.REJECTED else OrderStatus.OPEN,
                rejectReason = if (isRejected) rejectReason(it) else null,
                acceptedAt = it.acceptedAt,
                eligibleFrom = it.eligibleFrom,
                closedAt = if (isRejected) it.acceptedAt else null,
                reservedCents = it.reservedCents,
                reservedQuantity = it.reservedQuantity,
                referencePrice = it.referencePrice,
                orderType = it.orderType,
                limitPrice = it.limitPrice,
            )
        }

        val seenCreated = HashSet<Pair<Long, UUID>>()
        return commands.map { command ->
            val key = command.accountId to command.clientOrderId
            val order = created[key] ?: existing[key]
            when {
                order == null -> OrderAcceptOutcome(Result.ACCOUNT_NOT_FOUND)
                order.requestHash != command.requestHash -> OrderAcceptOutcome(Result.CONFLICT)
                else -> OrderAcceptOutcome(if (key in created && seenCreated.add(key)) Result.CREATED else Result.DUPLICATE, order)
            }
        }
    }

    private fun rejectReason(command: OrderCommand) =
        if (command.side == OrderSide.BUY) RejectReason.INSUFFICIENT_CASH else RejectReason.INSUFFICIENT_POSITION

    // 계좌가 있고 처음 보는 주문만 들어간다
    private fun insertNew(commands: List<OrderCommand>): Map<Pair<Long, UUID>, Long> {
        val rows = commands.joinToString {
            "(?::bigint, ?::uuid, ?::varchar, ?::varchar, ?::varchar, ?::bigint, ?::numeric, ?::bigint, ?::numeric, ?::numeric, " +
                "?::timestamptz, ?::timestamptz, ?::varchar, ?::numeric)"
        }
        // FOR KEY SHARE: 탈퇴와 겹치면 기다렸다가 FK 오류 대신 계좌 없음으로 끝난다
        val sql = """
            WITH input (account_id, client_order_id, request_hash, symbol, side, amount_cents, quantity,
                        reserved_cents, reserved_quantity, reference_price, accepted_at, eligible_from, order_type, limit_price)
                AS (VALUES $rows)
            INSERT INTO trade_order
                (account_id, client_order_id, request_hash, symbol, side, amount_cents, quantity,
                 reserved_cents, reserved_quantity, reference_price, status, accepted_at, eligible_from, order_type, limit_price)
            SELECT i.account_id, i.client_order_id, i.request_hash, i.symbol, i.side, i.amount_cents, i.quantity,
                   i.reserved_cents, i.reserved_quantity, i.reference_price, 'OPEN', i.accepted_at, i.eligible_from,
                   i.order_type, i.limit_price
            FROM input i JOIN trading_account a ON a.account_id = i.account_id
            ORDER BY i.account_id, i.client_order_id
            FOR KEY SHARE OF a
            ON CONFLICT (account_id, client_order_id) DO NOTHING
            RETURNING id, account_id, client_order_id
        """
        val setter = PreparedStatementSetter { ps ->
            var i = 0
            commands.forEach {
                ps.setLong(++i, it.accountId)
                ps.setObject(++i, it.clientOrderId)
                ps.setString(++i, it.requestHash)
                ps.setString(++i, it.symbol)
                ps.setString(++i, it.side.name)
                ps.setLongOrNull(++i, it.amountCents)
                ps.setBigDecimal(++i, it.quantity)
                ps.setLongOrNull(++i, it.reservedCents)
                ps.setBigDecimal(++i, it.reservedQuantity)
                ps.setBigDecimal(++i, it.referencePrice)
                ps.setInstant(++i, it.acceptedAt)
                ps.setInstant(++i, it.eligibleFrom)
                ps.setString(++i, it.orderType.name)
                ps.setBigDecimal(++i, it.limitPrice)
            }
        }
        val mapper = RowMapper { rs, _ ->
            (rs.getLong("account_id") to rs.getObject("client_order_id", UUID::class.java)) to rs.getLong("id")
        }
        return jdbc.query(sql, setter, mapper).toMap()
    }

    private fun findByKeys(keys: List<Pair<Long, UUID>>): Map<Pair<Long, UUID>, OrderView> {
        if (keys.isEmpty()) return emptyMap()
        val sql = "SELECT * FROM trade_order WHERE (account_id, client_order_id) IN (${keys.joinToString { "(?, ?)" }})"
        val args = keys.flatMap { listOf<Any>(it.first, it.second) }.toTypedArray()
        return jdbc.query(sql, orderMapper, *args).associateBy { it.accountId to it.clientOrderId }
    }

    // 탈퇴(FOR UPDATE)와 계좌 개설이 겹치지 않게 사용자 행을 잠근다. 사용자가 없으면 false
    fun lockUser(userId: Long): Boolean = jdbc.queryForList("SELECT id FROM users WHERE id = ? FOR KEY SHARE", userId).isNotEmpty()

    fun createAccount(accountId: Long, initialCashCents: Long): Boolean {
        val inserted = jdbc.update(
            "INSERT INTO trading_account (account_id, cash_available) VALUES (?, ?) ON CONFLICT DO NOTHING",
            accountId,
            initialCashCents,
        ) == 1
        if (inserted) {
            jdbc.update(
                "INSERT INTO cash_ledger (account_id, event_type, available_delta, reserved_delta) VALUES (?, 'DEPOSIT', ?, 0)",
                accountId,
                initialCashCents,
            )
        }
        return inserted
    }

    // 한 문장으로 읽어야 현금과 보유가 같은 시점이다
    fun findAccountWithPositions(accountId: Long): AccountResponse? {
        val rows = jdbc.query(
            "SELECT a.cash_available, a.cash_reserved, a.created_at, p.symbol, p.quantity, p.reserved_quantity " +
                "FROM trading_account a LEFT JOIN trade_position p ON p.account_id = a.account_id AND p.quantity > 0 " +
                "WHERE a.account_id = ? ORDER BY p.symbol",
            RowMapper { rs, _ ->
                val position = rs.getString("symbol")?.let {
                    PositionView(it, rs.getBigDecimal("quantity"), rs.getBigDecimal("reserved_quantity"))
                }
                AccountResponse(
                    rs.getLong("cash_available"), rs.getLong("cash_reserved"), rs.instant("created_at")!!, listOfNotNull(position),
                )
            },
            accountId,
        )
        return rows.firstOrNull()?.copy(positions = rows.flatMap { it.positions })
    }

    fun findOrder(accountId: Long, clientOrderId: UUID): OrderView? = jdbc.query(
        "SELECT * FROM trade_order WHERE account_id = ? AND client_order_id = ?",
        orderMapper,
        accountId,
        clientOrderId,
    ).firstOrNull()

    fun findOrders(accountId: Long, limit: Int): List<OrderView> =
        jdbc.query("SELECT * FROM trade_order WHERE account_id = ? ORDER BY id DESC LIMIT ?", orderMapper, accountId, limit)

    // 반드시 트랜잭션 안에서 부른다
    fun cancelOrder(accountId: Long, clientOrderId: UUID, nowProvider: () -> Instant, cancelDeadlineFn: (Instant) -> Instant): OrderView {
        // 체결 엔진과 같은 순서로 계좌부터 잠근다
        jdbc.queryForList("SELECT account_id FROM trading_account WHERE account_id = ? FOR NO KEY UPDATE", accountId)
        // 잠금을 기다린 시간까지 마감 판정에 들어가야 한다
        val now = nowProvider()
        val order = findOrder(accountId, clientOrderId) ?: throw BusinessException(TradingErrorCode.ORDER_NOT_FOUND)
        if (order.status != OrderStatus.OPEN) throw BusinessException(TradingErrorCode.ORDER_NOT_CANCELLABLE)
        if (order.orderType == OrderType.MARKET && !now.isBefore(cancelDeadlineFn(order.eligibleFrom))) {
            throw BusinessException(TradingErrorCode.CANCEL_DEADLINE_PASSED)
        }

        // 지정가 주문은 정산을 기다리는 중이어도 공개된 분봉이 체결 조건을 충족하면 취소를 막는다.
        val updated = jdbc.update(
            { connection ->
                connection.prepareStatement(
                    """
                    UPDATE trade_order o SET status = 'CANCELLED', closed_at = ?
                    WHERE o.id = ? AND o.status = 'OPEN'
                      AND (o.order_type = 'MARKET' OR NOT EXISTS (
                          SELECT 1 FROM minute_bar b WHERE $ORDER_BAR_ELIGIBLE AND $ORDER_BAR_NOT_HALTED
                      ))
                    """.trimIndent(),
                ).apply {
                    setInstant(1, now)
                    setLong(2, order.id)
                }
            },
        )
        if (updated != 1) {
            val error = if (order.orderType == OrderType.LIMIT) TradingErrorCode.CANCEL_DEADLINE_PASSED
                else TradingErrorCode.ORDER_NOT_CANCELLABLE
            throw BusinessException(error)
        }

        if (order.side == OrderSide.BUY) {
            val amount = order.reservedCents!!
            updateOne(
                "UPDATE trading_account SET cash_available = cash_available + ?, cash_reserved = cash_reserved - ? WHERE account_id = ?",
                amount,
                amount,
                accountId,
            )
            updateOne(
                "INSERT INTO cash_ledger (account_id, order_id, event_type, available_delta, reserved_delta) VALUES (?, ?, ?, ?, ?)",
                accountId,
                order.id,
                LedgerEventType.CANCEL_RELEASE.name,
                amount,
                -amount,
            )
        } else {
            updateOne(
                "UPDATE trade_position SET reserved_quantity = reserved_quantity - ? WHERE account_id = ? AND symbol = ?",
                order.reservedQuantity!!,
                accountId,
                order.symbol,
            )
        }
        return order.copy(status = OrderStatus.CANCELLED, closedAt = now)
    }

    private fun updateOne(sql: String, vararg args: Any) {
        check(jdbc.update(sql, *args) == 1) { "바뀐 행 수가 예상과 다릅니다: $sql" }
    }

    // 탈퇴 트랜잭션 안에서 부른다
    fun deleteAccountForWithdraw(accountId: Long) {
        val locked = jdbc.queryForList("SELECT account_id FROM trading_account WHERE account_id = ? FOR UPDATE", accountId)
        if (locked.isEmpty()) return
        listOf("cash_ledger", "trade_lot", "trade_position", "trade_order", "trading_account").forEach {
            jdbc.update("DELETE FROM $it WHERE account_id = ?", accountId)
        }
    }

    private val orderMapper = RowMapper { rs, _ ->
        OrderView(
            id = rs.getLong("id"),
            accountId = rs.getLong("account_id"),
            clientOrderId = rs.getObject("client_order_id", UUID::class.java),
            requestHash = rs.getString("request_hash"),
            symbol = rs.getString("symbol"),
            side = OrderSide.valueOf(rs.getString("side")),
            amountCents = rs.getObject("amount_cents") as Long?,
            quantity = rs.getBigDecimal("quantity"),
            status = OrderStatus.valueOf(rs.getString("status")),
            rejectReason = rs.getString("reject_reason")?.let(RejectReason::valueOf),
            acceptedAt = rs.instant("accepted_at")!!,
            eligibleFrom = rs.instant("eligible_from")!!,
            closedAt = rs.instant("closed_at"),
            fillBarAt = rs.instant("fill_bar_at"),
            fillPrice = rs.getBigDecimal("fill_price"),
            fillQuantity = rs.getBigDecimal("fill_quantity"),
            fillCents = rs.getObject("fill_cents") as Long?,
            publicationId = rs.getObject("publication_id") as Long?,
            signal = rs.getString("signal")?.let(SignalType::valueOf),
            reservedCents = rs.getObject("reserved_cents") as Long?,
            reservedQuantity = rs.getBigDecimal("reserved_quantity"),
            referencePrice = rs.getBigDecimal("reference_price"),
            orderType = OrderType.valueOf(rs.getString("order_type")),
            limitPrice = rs.getBigDecimal("limit_price"),
        )
    }
}
