package com.option.domain.journal

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.option.domain.journal.entity.Journal
import com.option.domain.journal.repository.JournalRepository
import com.option.domain.journal.service.JournalService
import com.option.domain.journal.vo.JournalDirection
import com.option.domain.market.entity.Instrument
import com.option.domain.market.entity.MarketSession
import com.option.domain.market.repository.InstrumentRepository
import com.option.domain.market.repository.MarketSessionRepository
import com.option.domain.market.util.MarketTime
import com.option.domain.market.vo.EventType
import com.option.domain.market.vo.SymbolGroup
import com.option.domain.model.calculator.ta.Grade
import com.option.domain.model.entity.ForwardReturn
import com.option.domain.model.entity.Publication
import com.option.domain.model.entity.TaScore
import com.option.domain.model.repository.ForwardReturnBatchRepository
import com.option.domain.model.repository.PublicationRepository
import com.option.domain.model.repository.TaScoreBatchRepository
import com.option.domain.model.vo.PublicationStatus
import com.option.support.IntegrationTest
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.put
import java.time.Clock
import java.time.LocalDate
import java.time.LocalTime

class JournalIntegrationTest : IntegrationTest() {
    @Autowired lateinit var mockMvc: MockMvc
    @Autowired lateinit var objectMapper: ObjectMapper
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var clock: Clock
    @Autowired lateinit var sessions: MarketSessionRepository
    @Autowired lateinit var instruments: InstrumentRepository
    @Autowired lateinit var publications: PublicationRepository
    @Autowired lateinit var taScores: TaScoreBatchRepository
    @Autowired lateinit var forwardReturns: ForwardReturnBatchRepository
    @Autowired lateinit var journals: JournalRepository
    @Autowired lateinit var journalService: JournalService

    private lateinit var days: List<LocalDate>
    private lateinit var token: String

    // 오늘 앞뒤로 거래일을 깔아 두고 지금 기록할 세션 target과 그 기준일 base를 잡는다
    private lateinit var target: LocalDate
    private lateinit var base: LocalDate

    @BeforeEach
    fun setUp() {
        jdbc.execute("TRUNCATE users, journal, ta_score, forward_return, publication, market_session, instrument RESTART IDENTITY CASCADE")
        val today = clock.instant().atZone(MarketTime.ET).toLocalDate()
        days = generateSequence(today.minusDays(12)) { it.plusDays(1) }.take(60).filter { it.dayOfWeek.value <= 5 }.toList()
        sessions.saveAll(
            days.map {
                MarketSession(
                    it,
                    it.atTime(LocalTime.of(9, 30)).atZone(MarketTime.ET).toInstant(),
                    it.atTime(LocalTime.of(16, 0)).atZone(MarketTime.ET).toInstant(),
                )
            },
        )
        listOf("AAA", "BBB").forEach { instruments.save(Instrument(symbol = it, name = it, symbolGroup = SymbolGroup.STOCK, inSp500 = true, asOfDate = today)) }
        target = days.first { it.atTime(LocalTime.of(9, 30)).atZone(MarketTime.ET).toInstant().isAfter(clock.instant()) }
        base = days[days.indexOf(target) - 1]

        val credentials = objectMapper.writeValueAsString(mapOf("email" to "j@example.com", "password" to "test-password"))
        mockMvc.post("/api/auth/sign-up") { contentType = MediaType.APPLICATION_JSON; content = credentials }
        token = data(mockMvc.post("/api/auth/login") { contentType = MediaType.APPLICATION_JSON; content = credentials })["accessToken"].asText()
    }

    private fun data(result: ResultActionsDsl): JsonNode = objectMapper.readTree(result.andReturn().response.contentAsString)["data"]

    private fun save(symbol: String, session: LocalDate, direction: String, direction5: String): ResultActionsDsl =
        mockMvc.put("/api/journals") {
            header("Authorization", "Bearer $token")
            contentType = MediaType.APPLICATION_JSON
            content = """{"symbol":"$symbol","targetSession":"$session","direction":"$direction","direction5":"$direction5","memo":"m"}"""
        }

    private fun list(): JsonNode = data(mockMvc.get("/api/journals") { header("Authorization", "Bearer $token") })

    // base를 기준일로 한 공개 발표와 점수 행. publishedAt이 지금보다 앞이면 화면에 보인다
    private fun publish(hoursAgo: Long): Long {
        val publication = publications.save(
            Publication(sessionDate = base, modelVersion = "composite-v1", status = PublicationStatus.PUBLISHED, publishedAt = clock.instant().minusSeconds(hoursAgo * 3600)),
        )
        taScores.insertAll(listOf("AAA", "BBB").map { score(publication.publicationId!!, it) })
        return publication.publicationId!!
    }

    private fun score(publicationId: Long, symbol: String) = TaScore(
        publicationId = publicationId, symbol = symbol, score = 7.67, rawScore = 9.58, factor = 0.8, grade = Grade.UP,
        validCount = 8, upCount = 3, neutralCount = 4, downCount = 1, split = false, rulesVersion = "r1", calibVersion = "calib-v1",
        trend = 0.6, momentum = 0.1667, volatility = 0.0, volume = 0.25, levels = 0.0, positioning = -0.25, options = 0.0, market = 0.0,
        events = listOf(EventType.JOBS), wallPublicationId = null, wallPut = null, wallCall = null,
        votes = emptyMap(), values = emptyMap(), extras = emptyMap(),
    )

    @Test
    fun `발표 전에 저장하면 비어 있다가 발표가 나오면 채워지고 발표 뒤 저장은 바로 채워진다`() {
        val saved = data(save("aaa", target, "UP", "HOLD"))
        assertThat(saved["symbol"].asText()).isEqualTo("AAA")
        assertThat(saved["appJudgment"].isNull).isTrue()
        assertThat(list()["closedSession"].asText()).isEqualTo(base.toString())

        val publicationId = publish(1)
        journalService.attachPublication(base)

        val after = list()
        assertThat(after["closedSession"].isNull).isTrue()
        val judgment = after["entries"][0]["appJudgment"]
        assertThat(judgment["publicationId"].asLong()).isEqualTo(publicationId)
        assertThat(judgment["baseSession"].asText()).isEqualTo(base.toString())
        assertThat(judgment["grade"].asText()).isEqualTo("UP")
        assertThat(judgment["categories"].map { it["id"].asText() })
            .containsExactly("trend", "momentum", "volatility", "volume", "levels", "positioning", "options", "market")

        val late = data(save("BBB", target, "DOWN", "UP"))
        assertThat(late["appJudgment"]["publicationId"].asLong()).isEqualTo(publicationId)
        assertThat(late["appJudgment"]["events"][0].asText()).isEqualTo("JOBS")
    }

    @Test
    fun `발표 시각 전에는 붙어 있어도 점수를 숨기고 마감 안내를 낸다`() {
        save("AAA", target, "UP", "UP")
        publish(-1)
        journalService.attachPublication(base)

        assertThat(journals.findAll().single().publicationId).isNotNull()
        val result = list()
        assertThat(result["entries"][0]["appJudgment"].isNull).isTrue()
        assertThat(result["closedSession"].asText()).isEqualTo(base.toString())
    }

    @Test
    fun `1일 5일 맞음 빗나감은 수익률 표로 계산하고 보류는 채점하지 않는다`() {
        val session = days[3]
        val before = days[2]
        val userId = jdbc.queryForObject("select id from users", Long::class.java)!!
        journals.save(Journal(userId = userId, symbol = "AAA", targetSession = session, direction = JournalDirection.UP, direction5 = JournalDirection.UP, memo = null))
        journals.save(Journal(userId = userId, symbol = "BBB", targetSession = session, direction = JournalDirection.DOWN, direction5 = JournalDirection.HOLD, memo = null))
        forwardReturns.insertAll(
            listOf(
                ForwardReturn(symbol = "AAA", baseSession = before, r1 = 0.0123, r5 = -0.02, r20 = null),
                ForwardReturn(symbol = "BBB", baseSession = before, r1 = 0.0, r5 = 0.01, r20 = null),
            ),
        )

        val entries = list()["entries"]
        val aaa = entries[0]
        assertThat(aaa["actualReturn"].asDouble()).isEqualTo(1.23)
        assertThat(aaa["hit"].asBoolean()).isTrue()
        assertThat(aaa["actualReturn5"].asDouble()).isEqualTo(-2.0)
        assertThat(aaa["hit5"].asBoolean()).isFalse()
        assertThat(aaa["targetSession5"].asText()).isEqualTo(days[7].toString())

        val bbb = entries[1]
        assertThat(bbb["hit"].asBoolean()).isFalse()
        assertThat(bbb["hit5"].isNull).isTrue()
        assertThat(bbb["actualReturn5"].asDouble()).isEqualTo(1.0)
    }

    @Test
    fun `없는 종목은 404 로그인 없이는 401이고 응답 키는 계약과 같다`() {
        save("ZZZ", target, "UP", "UP").andExpect { status { isNotFound() }; jsonPath("$.error.code") { value("M003") } }
        mockMvc.get("/api/journals").andExpect { status { isUnauthorized() } }
        mockMvc.put("/api/journals") { contentType = MediaType.APPLICATION_JSON; content = "{}" }.andExpect { status { isUnauthorized() } }

        publish(1)
        val saved = data(save("AAA", target, "UP", "HOLD"))
        assertThat(saved.fieldNames().asSequence().toSet()).containsExactlyInAnyOrder(
            "symbol", "targetSession", "targetSession5", "direction", "direction5", "memo", "actualReturn", "actualReturn5", "hit", "hit5", "appJudgment",
        )
        assertThat(saved["appJudgment"].fieldNames().asSequence().toSet()).containsExactlyInAnyOrder(
            "publicationId", "baseSession", "modelVersion", "grade", "score", "raw", "factor", "valid", "up", "neutral", "down",
            "split", "calibration", "events", "categories",
        )
        assertThat(list().fieldNames().asSequence().toSet()).containsExactlyInAnyOrder("targetSession", "targetSession5", "closedSession", "entries")
    }

    @Test
    fun `메모 500자 초과와 방향 enum 밖은 400이다`() {
        mockMvc.put("/api/journals") {
            header("Authorization", "Bearer $token")
            contentType = MediaType.APPLICATION_JSON
            content = """{"symbol":"AAA","targetSession":"$target","direction":"UP","direction5":"FLAT","memo":null}"""
        }.andExpect { status { isBadRequest() } }
        mockMvc.put("/api/journals") {
            header("Authorization", "Bearer $token")
            contentType = MediaType.APPLICATION_JSON
            content = """{"symbol":"AAA","targetSession":"$target","direction":"UP","direction5":"UP","memo":"${"가".repeat(501)}"}"""
        }.andExpect { status { isBadRequest() } }
    }
}
