package com.option.domain.trading

import com.option.domain.trading.intake.DirectOrderIntake
import com.option.domain.trading.repository.TradingJdbcRepository
import com.option.global.apiPayLoad.error.TradingErrorCode
import com.option.global.apiPayLoad.exception.BusinessException
import com.option.global.properties.TradingProperties
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.transaction.CannotCreateTransactionException
import org.springframework.transaction.PlatformTransactionManager

class DirectOrderIntakeTest {
    @Test
    fun `커넥션을 얻지 못하면 저장하지 않고 T009를 던진다`() {
        val repository = mock<TradingJdbcRepository>()
        val transactionManager = mock<PlatformTransactionManager>()
        whenever(transactionManager.getTransaction(any())).thenThrow(CannotCreateTransactionException("pool exhausted"))
        val intake = DirectOrderIntake(repository, mock(), mock(), SimpleMeterRegistry(), TradingProperties(), transactionManager)

        assertThatThrownBy { intake.submit(buy(1, 100)) }
            .isInstanceOfSatisfying(BusinessException::class.java) { assertThat(it.errorCode).isEqualTo(TradingErrorCode.INTAKE_TIMEOUT) }
        verify(repository, never()).accept(any())
    }
}
