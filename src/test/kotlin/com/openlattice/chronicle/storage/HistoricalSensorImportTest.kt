package com.openlattice.chronicle.storage

import com.openlattice.chronicle.services.download.SensorBurstExport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assume.assumeNotNull
import org.junit.Test
import java.sql.Connection
import java.sql.DriverManager
import java.sql.Statement
import java.time.OffsetDateTime
import java.util.UUID

/** run-transition.sh restores V17 and applies synthetic evidence before running this test. */
class HistoricalSensorImportTest {
    private val study = UUID.fromString("00000000-0000-4000-8000-000000000001")
    private val start = OffsetDateTime.parse("2026-01-01T01:00:00Z")

    @Test fun originalIdentitiesSurviveCompressionAndReplay() {
        val port = System.getenv("STORAGE_TARGET_PORT")
        assumeNotNull(port)
        val url = "jdbc:postgresql://127.0.0.1:${port.toInt()}/chronicle_migration_test"
        DriverManager.getConnection(url, "testuser", System.getenv("POSTGRES_PASSWORD")).use { db ->
            val importer = HistoricalSensorImport(db)
            db.createStatement().use { sql ->
                val captures = sql.executeQuery("""
                    SELECT first_row_id FROM public.v17_sensor_evidence
                    WHERE original_position = 0 ORDER BY sample_count DESC
                """).use { rows -> buildList { while (rows.next()) add(rows.getLong(1)) } }
                assertEquals(2, captures.size)
                checkChangedSourcesRefused(db, sql, importer, captures.first())
                db.withTransaction(rollbackOnSuccess = true) { captures.forEach(importer::convert) }
                repeat(2) { db.withTransaction { captures.forEach(importer::convert) } }
                sql.executeQuery("SELECT sum(constant_burst_count) FROM public.stream_days").use {
                    check(it.next())
                    assertEquals(1, it.getInt(1))
                }
                checkPurgeCutoff(db, sql, importer, captures.first())
                checkReadings(db, sql, importer, captures.first())
            }
        }
    }

    private fun checkChangedSourcesRefused(db: Connection, sql: Statement, importer: HistoricalSensorImport, first: Long) {
        for (mutation in listOf(
            "DELETE FROM public.v17_sensor_evidence WHERE original_position = 1",
            "UPDATE public.builds SET version = 'replacement'",
            "UPDATE public.uploads SET wire_bytes = 1",
            "UPDATE chronicle_v17.android_sensor_data SET x = 0",
        )) {
            assertThrows(IllegalStateException::class.java) {
                db.withTransaction(rollbackOnSuccess = true) {
                    sql.execute(mutation)
                    importer.convert(first)
                }
            }
        }
        db.withTransaction(rollbackOnSuccess = true) {
            sql.execute("UPDATE public.uploads SET records_duplicate = records_sent, records_stored = 0")
            sql.execute("""UPDATE public.v17_sensor_evidence e SET receipt_sha256 = sha256(record_send(u))
                FROM public.uploads u WHERE e.upload_id = u.upload_id""")
            assertThrows(IllegalStateException::class.java) { importer.convert(first) }
        }
    }

    private fun checkPurgeCutoff(db: Connection, sql: Statement, importer: HistoricalSensorImport, first: Long) {
        db.withTransaction(rollbackOnSuccess = true) {
            sql.execute("""INSERT INTO public.participant_purge_cutoffs (study_id, participant_block_token, cutoff_at)
                VALUES ('$study', public.chronicle_participant_block_token('$study', 'fixture'), '$start')""")
            importer.convert(first)
            sql.execute("UPDATE public.participant_purge_cutoffs SET cutoff_at = cutoff_at + interval '10 ms'")
            assertThrows(IllegalStateException::class.java) { importer.convert(first) }
            sql.execute("DELETE FROM public.android_sensor_bursts")
            assertThrows(IllegalStateException::class.java) { importer.convert(first) }
            sql.executeQuery("SELECT count(*) FROM public.android_sensor_bursts").use {
                check(it.next())
                assertEquals(0, it.getInt(1))
            }
        }
    }

    private fun checkReadings(db: Connection, sql: Statement, importer: HistoricalSensorImport, first: Long) {
        val export = SensorBurstExport(study, setOf("fixture"), start, start.plusSeconds(1), null)
        fun read() = db.prepareStatement(export.sql).use { query ->
            export.bind(query)
            query.executeQuery().use { export.readings(it).toList() }
        }
        sql.execute("SET ROLE chronicle_app")
        sql.execute("SET app.is_admin = 'false'")
        sql.execute("SET app.authorized_studies = '00000000-0000-4000-8000-000000000099'")
        assertEquals(0, read().size)
        sql.execute("SET app.authorized_studies = '$study'")
        val readings = read()
        assertEquals(3, readings.size)
        val expected = listOf(listOf(1.25f, -2.5f, 3.75f), listOf(1.5f, -2.25f, 3.5f),
            listOf(0.125f, -0.25f, 0.375f, 0.5f, 0.625f))
        for ((i, reading) in readings.withIndex()) {
            assertEquals("00000000-0000-4000-8000-0000000000${11 + i}", reading.sampleId)
            assertEquals(start.toInstant().plusMillis(10L * i), reading.instant)
            assertEquals(expected[i].map { it.toRawBits() }, (0 until reading.axisCount).map(reading::axisBits))
            val row = reading.row(true)
            assertEquals(listOf(-1, 3, 2)[i], row["accuracy"])
            assertEquals(start.plusHours(1), row["uploaded_at"])
        }
        sql.execute("RESET ROLE")
        db.withTransaction(rollbackOnSuccess = true) {
            sql.execute("DELETE FROM public.historical_sensor_samples WHERE original_position = 1")
            assertThrows(IllegalArgumentException::class.java) { read() }
            assertThrows(IllegalStateException::class.java) { importer.convert(first) }
        }
    }
}
