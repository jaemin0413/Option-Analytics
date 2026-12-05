package com.option.domain.collection.client

import com.option.global.properties.AlpacaProperties
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class AlpacaRateGateTest {
    @Test
    fun `여러 스레드가 불러도 호출 간격이 지켜지고 기다린 시간이 모두 기록된다`() {
        val registry = SimpleMeterRegistry()
        val gate = AlpacaRateGate(AlpacaProperties("k", "s", Duration.ofMillis(50)), registry)
        val calls = ConcurrentLinkedQueue<Long>()

        val pool = Executors.newFixedThreadPool(3)
        repeat(12) { pool.submit { gate.await(); calls += System.nanoTime() } }
        pool.shutdown()
        pool.awaitTermination(10, TimeUnit.SECONDS)

        // 깨어나는 시점이 조금씩 흔들려서 간격 하나하나는 들쭉날쭉하지만, 12번 호출에 11칸, 550ms 아래로는 못 줄어든다
        val sorted = calls.sorted()
        assertThat((sorted.last() - sorted.first()) / 1_000_000).isGreaterThanOrEqualTo(540)
        // 스레드 3개가 줄을 서면 호출마다 약 150ms씩 기다려 합이 1,500ms 근처다.
        // 잠금 안에서 재던 예전 방식은 호출당 50ms까지만 찍혀서 600ms를 넘을 수 없었다.
        val waited = registry.get("option.alpaca.gate.wait").timer().totalTime(TimeUnit.MILLISECONDS)
        assertThat(waited).isGreaterThan(1200.0)
    }
}
