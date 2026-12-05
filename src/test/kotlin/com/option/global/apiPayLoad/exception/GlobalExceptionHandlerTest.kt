package com.option.global.apiPayLoad.exception

import org.junit.jupiter.api.Test
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController

class GlobalExceptionHandlerTest {

    @RestController
    class SampleController {
        @GetMapping("/sample")
        fun sample(): String = "ok"

        @GetMapping("/boom")
        fun boom(): String = throw IllegalStateException("boom")
    }

    private val mockMvc = MockMvcBuilders.standaloneSetup(SampleController())
        .setControllerAdvice(GlobalExceptionHandler())
        .build()

    @Test
    fun `없는 주소는 404다`() {
        mockMvc.get("/nope").andExpect {
            status { isNotFound() }
            jsonPath("$.error.code") { value("C003") }
        }
    }

    @Test
    fun `지원하지 않는 메서드는 405다`() {
        mockMvc.post("/sample").andExpect {
            status { isMethodNotAllowed() }
            jsonPath("$.error.code") { value("C004") }
        }
    }

    @Test
    fun `예상하지 못한 예외는 500이다`() {
        mockMvc.get("/boom").andExpect {
            status { isInternalServerError() }
            jsonPath("$.error.code") { value("C002") }
        }
    }
}
