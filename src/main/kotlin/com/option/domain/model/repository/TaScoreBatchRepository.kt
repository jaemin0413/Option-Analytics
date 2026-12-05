package com.option.domain.model.repository

import com.fasterxml.jackson.databind.ObjectMapper
import com.option.domain.model.entity.TaScore
import com.option.global.common.setDoubleOrNull
import com.option.global.common.setInstant
import com.option.global.common.setLongOrNull
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import java.time.Clock

// 발표마다 종목 수백 행, 백테스트는 수십만 행이라 jpa의 saveAll 대신 한 번에 모아서 보낸다
// 실채점 행은 판단 기록이 참조해서 고치거나 지우는 메서드를 두지 않는다. 지우는 건 백테스트 행뿐이다
// 컬럼 추가 시 TaScore와 이 SQL을 같이 수정
@Repository
class TaScoreBatchRepository(
    private val jdbcTemplate: JdbcTemplate,
    private val objectMapper: ObjectMapper,
    private val clock: Clock,
) {
    fun insertAll(rows: List<TaScore>) {
        if (rows.isEmpty()) return
        val now = clock.instant()
        jdbcTemplate.batchUpdate(SQL, rows, 1000) { ps, r ->
            var i = 0
            ps.setLong(++i, r.publicationId)
            ps.setString(++i, r.symbol)
            ps.setDouble(++i, r.score)
            ps.setDouble(++i, r.rawScore)
            ps.setDouble(++i, r.factor)
            ps.setString(++i, r.grade.name)
            ps.setInt(++i, r.validCount)
            ps.setInt(++i, r.upCount)
            ps.setInt(++i, r.neutralCount)
            ps.setInt(++i, r.downCount)
            ps.setBoolean(++i, r.split)
            ps.setString(++i, r.rulesVersion)
            ps.setString(++i, r.calibVersion)
            ps.setDoubleOrNull(++i, r.trend)
            ps.setDoubleOrNull(++i, r.momentum)
            ps.setDoubleOrNull(++i, r.volatility)
            ps.setDoubleOrNull(++i, r.volume)
            ps.setDoubleOrNull(++i, r.levels)
            ps.setDoubleOrNull(++i, r.positioning)
            ps.setDoubleOrNull(++i, r.options)
            ps.setDoubleOrNull(++i, r.market)
            ps.setLongOrNull(++i, r.wallPublicationId)
            ps.setDoubleOrNull(++i, r.wallPut)
            ps.setDoubleOrNull(++i, r.wallCall)
            ps.setString(++i, objectMapper.writeValueAsString(r.events))
            ps.setString(++i, objectMapper.writeValueAsString(r.votes))
            ps.setString(++i, objectMapper.writeValueAsString(r.values))
            ps.setString(++i, objectMapper.writeValueAsString(r.extras))
            ps.setInstant(++i, now)
            ps.setInstant(++i, now)
        }
    }

    // 규칙이나 calib 버전이 바뀌면 백테스트만 다시 만든다. BACKFILL 발표에 딸린 행만 지워서 실채점 행에는 닿지 않는다
    fun deleteOutdatedBackfill(rulesVersion: String, calibVersion: String): Int =
        jdbcTemplate.update(DELETE_OUTDATED_BACKFILL, rulesVersion, calibVersion)

    // 백테스트 행을 전부 지운다. 다음 백테스트 잡이 다시 만든다
    fun deleteBackfill(): Int = jdbcTemplate.update(DELETE_BACKFILL)

    companion object {
        private const val DELETE_BACKFILL = """
            delete from ta_score t
            using publication p
            where p.publication_id = t.publication_id and p.status = 'BACKFILL'
        """

        private const val DELETE_OUTDATED_BACKFILL = """
            delete from ta_score t
            using publication p
            where p.publication_id = t.publication_id
              and p.status = 'BACKFILL'
              and (t.rules_version <> ? or t.calib_version <> ?)
        """

        private const val SQL = """
            insert into ta_score (
                publication_id, symbol, score, raw_score, factor, grade, valid_count, up_count, neutral_count, down_count, split,
                rules_version, calib_version,
                trend, momentum, volatility, volume, levels, positioning, options, market,
                wall_publication_id, wall_put, wall_call,
                events, votes, values, extras, created_at, updated_at
            ) values (
                ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?,
                ?::jsonb, ?::jsonb, ?::jsonb, ?::jsonb, ?, ?
            )
        """
    }
}
