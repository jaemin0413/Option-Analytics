package com.option.domain.user

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.option.support.IntegrationTest
import io.jsonwebtoken.Jwts
import io.jsonwebtoken.io.Decoders
import io.jsonwebtoken.security.Keys
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.delete
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import java.util.Date

class AuthIntegrationTest : IntegrationTest() {
    @Autowired lateinit var mockMvc: MockMvc
    @Autowired lateinit var objectMapper: ObjectMapper
    @Autowired lateinit var jdbc: JdbcTemplate

    private val email = "tester@example.com"
    private val password = "test-password"
    // IntegrationTest에서 넣는 jwt.secret과 같은 값
    private val key = Keys.hmacShaKeyFor(Decoders.BASE64.decode("dGVzdC1zZWNyZXQtdGVzdC1zZWNyZXQtdGVzdC1zZWNyZXQ="))

    @BeforeEach
    fun clean() {
        jdbc.execute("TRUNCATE users RESTART IDENTITY")
    }

    private fun postJson(url: String, body: Map<String, String>): ResultActionsDsl =
        mockMvc.post(url) {
            contentType = MediaType.APPLICATION_JSON
            content = objectMapper.writeValueAsString(body)
        }

    private fun ResultActionsDsl.data(): JsonNode =
        objectMapper.readTree(andReturn().response.contentAsString)["data"]

    private fun signUpAndLogin(): JsonNode {
        postJson("/api/auth/sign-up", mapOf("email" to email, "password" to password)).andExpect { status { isOk() } }
        return postJson("/api/auth/login", mapOf("email" to email, "password" to password))
            .andExpect { status { isOk() } }
            .data()
    }

    private fun journals(token: String): ResultActionsDsl =
        mockMvc.get("/api/journals") { header("Authorization", "Bearer $token") }

    @Test
    fun `토큰 없이는 막히고 로그인해서 받은 액세스 토큰으로는 쓸 수 있다`() {
        mockMvc.get("/api/journals").andExpect { status { isUnauthorized() } }

        val tokens = signUpAndLogin()

        journals(tokens["accessToken"].asText()).andExpect { status { isOk() } }
    }

    @Test
    fun `공개 경로는 토큰이 없거나 만료돼도 열리고 판단 기록은 막힌다`() {
        val expired = Jwts.builder().subject("1").claim("category", "access")
            .expiration(Date(System.currentTimeMillis() - 1000)).signWith(key).compact()

        mockMvc.get("/api/tickers?q=A").andExpect { status { is2xxSuccessful() } }
        mockMvc.get("/api/tickers?q=A") { header("Authorization", "Bearer $expired") }.andExpect { status { is2xxSuccessful() } }
        mockMvc.get("/api/tickers?q=A") { header("Authorization", "Bearer garbage") }.andExpect { status { is2xxSuccessful() } }
        journals(expired).andExpect { status { isUnauthorized() } }
    }

    @Test
    fun `같은 이메일로 다시 가입하거나 비밀번호가 틀리면 실패한다`() {
        signUpAndLogin()

        postJson("/api/auth/sign-up", mapOf("email" to email, "password" to password))
            .andExpect { status { isConflict() }; jsonPath("$.error.code") { value("A003") } }
        postJson("/api/auth/login", mapOf("email" to email, "password" to "wrong-password"))
            .andExpect { status { isUnauthorized() }; jsonPath("$.error.code") { value("A002") } }
        postJson("/api/auth/sign-up", mapOf("email" to "not-email", "password" to "short"))
            .andExpect { status { isBadRequest() } }
    }

    @Test
    fun `리프레시 토큰은 액세스 토큰 대신 못 쓴다`() {
        val tokens = signUpAndLogin()

        journals(tokens["refreshToken"].asText()).andExpect { status { isUnauthorized() } }
        journals("garbage").andExpect { status { isUnauthorized() } }
    }

    @Test
    fun `재발급하면 이전 리프레시 토큰은 다시 못 쓴다`() {
        val old = signUpAndLogin()["refreshToken"].asText()

        val renewed = postJson("/api/auth/reissue", mapOf("refreshToken" to old)).andExpect { status { isOk() } }.data()

        journals(renewed["accessToken"].asText()).andExpect { status { isOk() } }
        postJson("/api/auth/reissue", mapOf("refreshToken" to old)).andExpect { status { isUnauthorized() } }
    }

    @Test
    fun `로그아웃하면 재발급이 안 되고 탈퇴하면 로그인이 안 된다`() {
        val tokens = signUpAndLogin()
        val access = tokens["accessToken"].asText()

        mockMvc.post("/api/auth/logout") { header("Authorization", "Bearer $access") }.andExpect { status { isOk() } }
        postJson("/api/auth/reissue", mapOf("refreshToken" to tokens["refreshToken"].asText()))
            .andExpect { status { isUnauthorized() } }

        mockMvc.delete("/api/auth/withdraw") { header("Authorization", "Bearer $access") }.andExpect { status { isOk() } }
        postJson("/api/auth/login", mapOf("email" to email, "password" to password))
            .andExpect { status { isUnauthorized() } }
        mockMvc.post("/api/auth/logout") { header("Authorization", "Bearer $access") }
            .andExpect { jsonPath("$.error.code") { value("A006") } }
    }
}
