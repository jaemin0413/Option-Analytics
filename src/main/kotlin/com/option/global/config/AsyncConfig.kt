package com.option.global.config

import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor

@Configuration
class AsyncConfig {

    // 백필은 하나의 스레드에서 작업
    @Bean
    fun backgroundExecutor(): ThreadPoolTaskExecutor {
        val executor = ThreadPoolTaskExecutor()
        executor.corePoolSize = 1
        executor.maxPoolSize = 1
        executor.queueCapacity = 0
        executor.setThreadNamePrefix("background-")
        return executor
    }

    // 수동 요청을 대기시키면 실행 창이 지나도록 예약 실행을 막을 수 있어 포화 시 즉시 거절한다
    @Bean
    fun manualExecutor(): ThreadPoolTaskExecutor {
        val executor = ThreadPoolTaskExecutor()
        executor.corePoolSize = 2
        executor.maxPoolSize = 2
        executor.queueCapacity = 0
        executor.setThreadNamePrefix("manual-")
        return executor
    }
}
