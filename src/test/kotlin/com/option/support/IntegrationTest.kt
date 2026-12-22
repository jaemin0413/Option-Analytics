package com.option.support

import com.sun.net.httpserver.HttpServer
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.jdbc.Sql
import org.testcontainers.containers.PostgreSQLContainer
import java.net.InetSocketAddress
import java.nio.file.Files

// 컨테이너와 가짜 외부 API는 테스트 전체에서 하나만 띄운다. H2로는 ON CONFLICT와 FOR SHARE를 재현할 수 없다.
@SpringBootTest
@AutoConfigureMockMvc
@Sql(
    statements = [
        """
        create unique index if not exists uq_option_daily_session_feed_underlying_contract
        on option_daily (session_date, feed, underlying, contract_symbol);
        """,
    ],
    executionPhase = Sql.ExecutionPhase.BEFORE_TEST_CLASS,
)
abstract class IntegrationTest {
    companion object {
        private val postgres = PostgreSQLContainer("postgres:16-alpine").apply { start() }

        val fakeAlpaca: FakeHttpApi = FakeHttpApi()

        @JvmStatic
        @DynamicPropertySource
        fun properties(registry: DynamicPropertyRegistry) {
            registry.add("spring.datasource.url", postgres::getJdbcUrl)
            registry.add("spring.datasource.username", postgres::getUsername)
            registry.add("spring.datasource.password", postgres::getPassword)
            registry.add("spring.http.client.read-timeout") { "1s" }
            registry.add("management.server.port") { "0" }
            registry.add("scheduling.enabled") { "false" }
            registry.add("jwt.secret") { "dGVzdC1zZWNyZXQtdGVzdC1zZWNyZXQtdGVzdC1zZWNyZXQ=" }
            registry.add("alpaca.key-id") { "test-key" }
            registry.add("alpaca.secret-key") { "test-secret" }
            registry.add("alpaca.min-call-interval") { "0ms" }
            registry.add("alpaca.rate-limit-wait") { "0ms" }
            registry.add("alpaca.retry-backoff") { "0ms" }
            registry.add("alpaca.data-url") { fakeAlpaca.url }
            registry.add("alpaca.trading-url") { fakeAlpaca.url }
            registry.add("finnhub.base-url") { fakeAlpaca.url }
            registry.add("finnhub.api-key") { "test-finnhub" }
            registry.add("public-source.cboe-daily-url") { fakeAlpaca.url + "/cboe" }
            registry.add("public-source.cnn-fear-greed-url") { fakeAlpaca.url + "/cnn/graphdata" }
            registry.add("public-source.cnn-fear-greed-fallback-url") { fakeAlpaca.url + "/cnn/mirror.csv" }
            registry.add("cnn.user-agent") { "Mozilla/5.0 (Test) Chrome/131.0.0.0" }
            registry.add("storage.min-free-bytes") { "0" }
            registry.add("storage.stop-background-free-ratio") { "0" }
            registry.add("storage.stop-collection-free-ratio") { "0" }
            val dir = Files.createTempDirectory("option-test")
            registry.add("storage.raw-dir") { dir.resolve("raw").toString() }
            registry.add("universe.only") { "AAA,BBB" }
        }
    }
}

// 경로별로 응답을 정해 두는 가짜 API. 원하는 응답 코드와 지연을 넣어 장애를 만든다.
class FakeHttpApi {
    // dripMillis를 주면 본문을 나눠 보내 전체 시간만 길고 멈추지는 않는 느린 전송을 만든다.
    data class Reply(val status: Int = 200, val body: String = "{}", val delayMillis: Long = 0, val dripMillis: Long = 0)

    private val routes = java.util.concurrent.ConcurrentHashMap<String, (String) -> Reply>()
    private val onceRoutes = java.util.concurrent.ConcurrentHashMap<String, java.util.Queue<Reply>>()
    private val callsByPath = java.util.concurrent.ConcurrentHashMap<String, Int>()
    val queries = java.util.concurrent.CopyOnWriteArrayList<String>()
    val requestHeaders = java.util.concurrent.ConcurrentHashMap<String, Map<String, List<String>>>()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = java.util.concurrent.Executors.newCachedThreadPool()
        createContext("/") { exchange ->
            val query = exchange.requestURI.query.orEmpty()
            queries += query
            val path = exchange.requestURI.path
            callsByPath.merge(path, 1, Int::plus)
            requestHeaders[path] = exchange.requestHeaders.entries.associate { (k, v) -> k.lowercase() to v.toList() }
            val reply = onceRoutes[path]?.poll() ?: routes[path]?.invoke(query) ?: Reply(404, "{}")
            if (reply.delayMillis > 0) Thread.sleep(reply.delayMillis)
            val bytes = reply.body.toByteArray()
            exchange.sendResponseHeaders(reply.status, bytes.size.toLong())
            exchange.responseBody.use { out ->
                if (reply.dripMillis == 0L) {
                    out.write(bytes)
                } else {
                    bytes.toList().chunked(bytes.size / 5 + 1).forEach { part ->
                        out.write(part.toByteArray())
                        out.flush()
                        Thread.sleep(reply.dripMillis)
                    }
                }
            }
        }
        start()
    }

    val url: String get() = "http://127.0.0.1:${server.address.port}"

    fun calls(path: String): Int = callsByPath[path] ?: 0

    fun on(path: String, reply: Reply) {
        on(path) { reply }
    }

    fun on(path: String, reply: (String) -> Reply) {
        routes[path] = reply
    }

    // 다음 호출 한 번만 이 응답을 주고, 그 뒤로는 on으로 정한 응답으로 돌아간다
    fun once(path: String, reply: Reply) {
        onceRoutes.computeIfAbsent(path) { java.util.concurrent.ConcurrentLinkedQueue() }.add(reply)
    }

    fun reset() {
        routes.clear()
        onceRoutes.clear()
        callsByPath.clear()
        queries.clear()
        requestHeaders.clear()
    }
}
