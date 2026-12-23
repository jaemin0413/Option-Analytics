package com.option.domain.trading.service

import com.option.domain.market.service.UniverseService
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.event.EventListener
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.util.concurrent.TimeUnit

// 접수 경로에서 DB를 읽지 않도록 거래 가능 종목을 메모리에 둔다
@Component
class TradingSymbolCache(private val universeService: UniverseService) {
    @Volatile private var symbols: Set<String> = emptySet()

    // 분봉 작업이 없는 시간에도 유니버스 변경을 반영한다. 조회가 실패하면 기존 목록이 남는다
    @EventListener(ApplicationReadyEvent::class)
    @Scheduled(initialDelay = 10, fixedDelay = 10, timeUnit = TimeUnit.MINUTES)
    fun refresh() {
        symbols = universeService.symbols().mapTo(HashSet()) { it.uppercase() }
    }

    fun isAllowed(symbol: String): Boolean = symbol in symbols
}
