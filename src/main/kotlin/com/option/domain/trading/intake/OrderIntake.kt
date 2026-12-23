package com.option.domain.trading.intake

import com.option.domain.trading.dto.OrderAcceptOutcome
import com.option.domain.trading.dto.OrderCommand
import java.util.concurrent.CompletableFuture

// future는 주문이 커밋된 뒤에만 완료해야 한다
interface OrderIntake {
    fun submit(command: OrderCommand): CompletableFuture<OrderAcceptOutcome>
}
