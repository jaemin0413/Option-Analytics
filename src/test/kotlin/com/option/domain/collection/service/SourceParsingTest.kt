package com.option.domain.collection.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.option.domain.market.util.OccSymbol
import com.option.domain.market.vo.EventType
import com.option.domain.market.vo.OptionType
import com.option.domain.market.util.SessionCalendar
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.time.LocalDate

class SourceParsingTest {
    private val mapper = ObjectMapper()

    @Test
    fun `OCC 심볼을 해석하고 조정 계약을 구분한다`() {
        val occ = OccSymbol.parse("SPY261120C00650500")!!

        assertThat(occ.expiration).isEqualTo(LocalDate.of(2026, 11, 20))
        assertThat(occ.type).isEqualTo(OptionType.CALL)
        assertThat(occ.strike).isEqualTo(650.5)
        assertThat(occ.isStandardFor("SPY")).isTrue()
        assertThat(OccSymbol.parse("1SPY261120C00650000")!!.isStandardFor("SPY")).isFalse()
        assertThat(OccSymbol.parse("BRKB261120C00500000")!!.isStandardFor("BRK.B")).isTrue()
        assertThat(OccSymbol.parse("not-a-symbol")).isNull()
    }

    @Test
    fun `스냅샷 응답을 행으로 바꾼다 - 결측 그릭스는 null이다`() {
        val session = LocalDate.of(2026, 10, 30)
        val json = mapper.readTree(
            """
            {"dailyBar":{"c":0.06,"h":0.06,"l":0.02,"n":49,"o":0.05,"t":"2026-10-30T04:00:00Z","v":1463,"vw":0.039},
             "greeks":{"delta":0.01,"gamma":0.0015,"rho":0.0003,"theta":-0.08,"vega":0.0085},
             "impliedVolatility":0.5641,
             "latestQuote":{"ap":0.08,"bp":0.04,"t":"2026-10-30T19:59:59.694225901Z"},
             "latestTrade":{"p":0.06}}
            """,
        )

        val row = SnapshotCollector.toRow("AAPL", "AAPL261104C00395000", json, session, Instant.EPOCH)!!

        assertThat(row.barDate).isEqualTo(session)
        assertThat(row.gamma).isEqualTo(0.0015)
        assertThat(row.volume).isEqualTo(1463)
        assertThat(row.strike).isEqualTo(395.0)

        val bare = SnapshotCollector.toRow("AAPL", "AAPL261104C00395000", mapper.readTree("""{"latestQuote":{"ap":1,"bp":0.5}}"""), session, Instant.EPOCH)!!
        assertThat(bare.gamma).isNull()
        assertThat(bare.impliedVol).isNull()
        assertThat(bare.barDate).isNull()
    }

    @Test
    fun `SPDR 보유종목에서 머리글 아래 티커만 읽는다`() {
        val bytes = ByteArrayOutputStream().use { out ->
            XSSFWorkbook().use { workbook ->
                val sheet = workbook.createSheet()
                listOf(
                    listOf("Fund Name:", "SPDR"),
                    listOf("Name", "Ticker", "Weight"),
                    listOf("APPLE INC", "AAPL", "7"),
                    listOf("BERKSHIRE", "BRK.B", "1"),
                    listOf("US DOLLAR", "-", "0"),
                    emptyList(),
                    listOf("Past performance", "NOTE"),
                ).forEachIndexed { rowIndex, cells ->
                    val row = sheet.createRow(rowIndex)
                    cells.forEachIndexed { cell, value -> row.createCell(cell).setCellValue(value) }
                }
                workbook.write(out)
            }
            out.toByteArray()
        }

        assertThat(ExternalSourceCollector.parseHoldings(bytes)).containsOnlyKeys("AAPL", "BRK.B")
    }

    @Test
    fun `장 마감 후 실적만 다음 세션을 이벤트일로 잡는다`() {
        val friday = LocalDate.of(2026, 10, 30)
        val monday = LocalDate.of(2026, 11, 2)
        val sessions = SessionCalendar(listOf(friday, monday))
        fun event(hour: String) = ExternalSourceCollector.toEarningsEvent(
            mapper.readTree("""{"symbol":"AAA","date":"2026-10-30","hour":"$hour"}"""),
            sessions,
        )

        assertThat(event("amc").eventDate).isEqualTo(monday)
        assertThat(event("amc").title).contains("2026-10-30")
        assertThat(event("bmo").eventDate).isEqualTo(friday)
        assertThat(event("dmh").eventDate).isEqualTo(friday)
        assertThat(event("").eventDate).isEqualTo(friday)
    }

    @Test
    fun `같은 회사의 다른 상장 주식도 실적 이벤트 대상이다`() {
        assertThat(ExternalSourceCollector.shareClasses("NWSA")).containsExactly("NWS", "NWSA")
        assertThat(ExternalSourceCollector.shareClasses("GOOG")).containsExactly("GOOG", "GOOGL")
        assertThat(ExternalSourceCollector.shareClasses("AAPL")).containsExactly("AAPL")
    }

    @Test
    fun `CBOE 전체 PCR을 읽는다`() {
        val json = mapper.readTree("""{"ratios":[{"name":"INDEX PUT/CALL RATIO","value":"1.03"},{"name":"TOTAL PUT/CALL RATIO","value":"0.90"}]}""")

        assertThat(ExternalSourceCollector.parseTotalPcr(json)).isEqualTo(0.90)
        assertThat(ExternalSourceCollector.parseTotalPcr(mapper.readTree("{}"))).isNull()
    }

    @Test
    fun `연준 일정에서 FOMC 회의 결정일만 뽑는다`() {
        val json = mapper.readTree(
            """
            {"events":[
              {"title":"FOMC Meeting","month":"2026-12","days":"9","type":"FOMC"},
              {"title":"FOMC meeting","month":"2019-01","days":"29-30","type":"FOMC"},
              {"title":"FOMC Minutes","month":"2026-12","days":"30","type":"FOMC"},
              {"title":"Speech","month":"2026-05","days":"14","type":"Speeches"},
              {"title":"no month","type":"FOMC"}
            ]}
            """,
        )

        assertThat(ExternalSourceCollector.parseFomc(json)).containsExactly(LocalDate.of(2026, 12, 9), LocalDate.of(2019, 1, 30))
    }

    @Test
    fun `CBOE 이력 CSV는 마지막 열을 값으로 읽고 깨진 줄은 건너뛴다`() {
        val one = "DATE,VVIX\n03/06/2006,71.730000\nbad,1\n12/04/2026,101.44\n"
        val ohlc = "DATE,OPEN,HIGH,LOW,CLOSE\n12/04/2026,20.5,23.7,19.55,22.55\n"

        assertThat(ExternalSourceCollector.parseCboeHistory(one))
            .containsExactly(LocalDate.of(2006, 3, 6) to 71.73, LocalDate.of(2026, 12, 4) to 101.44)
        assertThat(ExternalSourceCollector.parseCboeHistory(ohlc)).containsExactly(LocalDate.of(2026, 12, 4) to 22.55)
    }

    @Test
    fun `CNN 응답에서 날짜와 점수를 읽고 같은 날짜 중복은 최신 시각 값만 남긴다`() {
        val json = mapper.readTree(
            """{"fear_and_greed_historical":{"data":[
              {"x":1764806400000.0,"y":23.5,"rating":"fear"},
              {"x":1764892794000.0,"y":24.1,"rating":"Extreme Fear"},
              {"x":0,"y":1},
              {"x":1764892800000,"y":null}
            ]}}""",
        )

        assertThat(ExternalSourceCollector.parseCnnFearGreed(json))
            .containsExactly(Triple(LocalDate.of(2025, 12, 4), 24.1, "extreme fear"))
        assertThat(ExternalSourceCollector.parseCnnFearGreed(mapper.readTree("{}"))).isEmpty()
    }

    @Test
    fun `CNN 미러 CSV를 읽고 같은 날짜 중복은 마지막 줄을 남긴다`() {
        val csv = """
            Date,Fear Greed,Rating
            2026-12-03,41.94,fear
            2026-12-04,39.80,fear
            2026-12-04,39.83,Fear
            bad-date,50.0,neutral
            2026-12-05,not-a-number,greed
        """.trimIndent()

        assertThat(ExternalSourceCollector.parseCnnFallbackCsv(csv)).containsExactly(
            Triple(LocalDate.of(2026, 12, 3), 41.94, "fear"),
            Triple(LocalDate.of(2026, 12, 4), 39.83, "fear"),
        )
    }

    @Test
    fun `CNN 요청 헤더에 브라우저 필수 헤더가 포함된다`() {
        val headers = ExternalSourceCollector.cnnHeaders("Mozilla/5.0 Test")

        assertThat(headers)
            .containsEntry("User-Agent", "Mozilla/5.0 Test")
            .containsEntry("Referer", "https://edition.cnn.com/markets/fear-and-greed")
            .containsEntry("Origin", "https://edition.cnn.com")
            .containsKey("Accept")
            .containsKey("Accept-Language")
    }

    @Test
    fun `seed CSV를 읽는다`() {
        assertThat(SeedCollector.parseCnnSeed("date,score\n2024-01-02,79.71\n\n"))
            .containsExactly(LocalDate.of(2024, 1, 2) to 79.71)

        val events = SeedCollector.parseEventSeed("event_date,event_type,source_url\n2024-01-31,FOMC,http://a\n2024-02-13,CPI,http://b\n")

        assertThat(events.map { it.eventType }).containsExactly(EventType.FOMC, EventType.CPI)
        assertThat(events[0].title).isEqualTo("FOMC Meeting")
        assertThat(events[0].source).isEqualTo("fed")
        assertThat(events[1].title).isEqualTo("CPI")
        assertThat(events[1].source).isEqualTo("fred")
    }
}
