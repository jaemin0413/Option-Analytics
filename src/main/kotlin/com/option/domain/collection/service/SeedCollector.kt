package com.option.domain.collection.service

import com.option.domain.market.entity.EventCalendar
import com.option.domain.market.entity.MacroDaily
import com.option.domain.market.repository.EventCalendarRepository
import com.option.domain.market.repository.MacroDailyRepository
import com.option.domain.market.vo.EventType
import com.option.domain.market.vo.MacroSeries
import org.springframework.core.io.ClassPathResource
import org.springframework.stereotype.Service
import java.time.Clock
import java.time.LocalDate

// 한 번만 넣는 과거 자료. 여러 번 돌려도 있는 날짜는 건너뛴다
@Service
class SeedCollector(
    private val macroDailyRepository: MacroDailyRepository,
    private val eventCalendarRepository: EventCalendarRepository,
    private val stockBarCollector: StockBarCollector,
    private val jobRunner: JobRunner,
    private val clock: Clock,
) {
    // 두 파일을 따로 넣는다
    fun seed(context: RunContext) {
        jobRunner.isolated(context, "SEED:CNN") { seedCnn(context) }
        jobRunner.isolated(context, "SEED:EVENTS") { seedEvents(context) }
        stockBarCollector.fillVolumeAdj(context)
    }

    // cnn 공포탐욕 과거분
    private fun seedCnn(context: RunContext) {
        val rows = parseCnnSeed(readSeed("cnn_fear_greed.csv"))
        jobRunner.inTransaction(context) {
            val known = macroDailyRepository.findDates(MacroSeries.CNN_FEAR_GREED).toSet()
            val now = clock.instant()
            val added = rows.filter { it.first !in known }
                .map { MacroDaily(series = MacroSeries.CNN_FEAR_GREED, obsDate = it.first, value = it.second, provider = "cnn", receivedAt = now) }
            macroDailyRepository.saveAll(added)
            context.rowsWritten += added.size
        }
    }

    // 거시 일정 과거분
    private fun seedEvents(context: RunContext) {
        val events = parseEventSeed(readSeed("macro_events.csv"))
        jobRunner.inTransaction(context) {
            val added = events.filterNot {
                eventCalendarRepository.existsByEventDateAndEventTypeAndSymbol(it.eventDate, it.eventType, it.symbol)
            }
            eventCalendarRepository.saveAll(added)
            context.rowsWritten += added.size
        }
    }

    private fun readSeed(name: String): String =
        ClassPathResource("seed/$name").inputStream.use { String(it.readBytes(), Charsets.UTF_8) }

    companion object {
        // 열은 date,score
        fun parseCnnSeed(csv: String): List<Pair<LocalDate, Double>> = csv.lines().drop(1).mapNotNull { line ->
            val cells = line.trim().split(",")
            val value = cells.getOrNull(1)?.toDoubleOrNull()
            if (cells.size < 2 || value == null) null else LocalDate.parse(cells[0]) to value
        }

        // 열은 event_date,event_type,source_url. 값은 지금 FOMC나 FRED 수집이 넣는 모양에 맞춘다
        fun parseEventSeed(csv: String): List<EventCalendar> = csv.lines().drop(1).filter { it.isNotBlank() }.map { line ->
            val cells = line.trim().split(",")
            val type = EventType.valueOf(cells[1].trim())
            val title = if (type == EventType.FOMC) "FOMC Meeting" else type.name
            val source = if (type == EventType.FOMC) "fed" else "fred"
            EventCalendar(eventDate = LocalDate.parse(cells[0].trim()), eventType = type, symbol = "", title = title, source = source)
        }
    }
}
