package com.openlattice.chronicle.services.upload

import com.openlattice.chronicle.android.AndroidSensorSample
import com.openlattice.chronicle.android.AndroidSensorType
import com.openlattice.chronicle.android.UploadRowRejectionReason
import com.openlattice.chronicle.services.studies.CollectionUploadRequest
import com.openlattice.chronicle.storage.HistoricalSensorImport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assume.assumeNotNull
import org.junit.Test
import java.sql.DriverManager
import java.sql.Statement
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** Run against the empty encrypted storage fixture from src/test/docker/storage/run.sh. */
class ConvertedSensorRetryTest {
    @Test fun convertedUsesJdbcInstantAndZoneNameWhileFreshKeepsItsOffset() {
        val port = System.getenv("SENSOR_FIXTURE_PORT")
        assumeNotNull(port)
        val url = "jdbc:postgresql://127.0.0.1:${port.toInt()}/chronicle?socketTimeout=30"
        DriverManager.getConnection(url, "chronicle", System.getenv("SENSOR_FIXTURE_PASSWORD")).use { db ->
            db.autoCommit = false
            val study = UUID.randomUUID()
            val device = UUID.randomUUID()
            val sample = AndroidSensorSample(UUID.randomUUID(), AndroidSensorType.accelerometer,
                OffsetDateTime.parse("2026-07-01T12:00:00.123456789Z"), "America/Chicago", x = 1f, values = listOf(1f))
            db.createStatement().use { sql ->
                seedStudy(sql, study, device)
                val writer = StorageIngest(db, CollectionUploadRequest(study, "fixture", device, 7, 12), 100, 80)
                val stream = writer.stream("android_sensor_accelerometer")
                val receipt = writer.receipt(1, 1, 1, 1)
                writer.zone(sample.timezone)
                seedV17Sample(sql, writer, sample, stream, receipt)
                HistoricalSensorImport(db).convert(1)
                sql.execute("""
                    INSERT INTO client_sensor_ids
                    SELECT stream_id, capture_seq, sample_id, original_position FROM historical_sensor_samples;
                    SET LOCAL ROLE chronicle_app
                """)
                checkRetries(writer, sample, receipt)
            }
            db.rollback()
        }
    }

    private fun seedStudy(sql: Statement, study: UUID, device: UUID) {
        sql.execute("""
            SET LOCAL app.authorized_studies = '$study';
            INSERT INTO studies(study_id, settings) VALUES ('$study', '{}');
            INSERT INTO study_participants(study_id, participant_id) VALUES ('$study', 'fixture');
            INSERT INTO devices(study_id, participant_id, random_device_id, device_type)
                VALUES ('$study', 'fixture', '$device', 'Android');
            INSERT INTO builds VALUES (DEFAULT, 'android', 'direct', 'fixture', '102');
            CREATE SCHEMA chronicle_v17;
            CREATE FUNCTION chronicle_v17_cutoff(uuid, text) RETURNS timestamptz LANGUAGE sql AS 'SELECT NULL::timestamptz';
        """)
    }

    private fun seedV17Sample(sql: Statement, writer: StorageIngest, sample: AndroidSensorSample, stream: Long, receipt: Long) {
        // Bind the original OffsetDateTime with setObject, just as AndroidSensorDataWriter did.
        writer.execute("""
            CREATE TABLE chronicle_v17.android_sensor_data AS
            SELECT 1::bigint legacy_row_id, ?::uuid sample_id, ?::timestamptz sample_timestamp,
                   ?::text timezone, 'accelerometer'::text sensor_type, now() uploaded_at,
                   1::real x, NULL::real y, NULL::real z, NULL::real w, NULL::int accuracy,
                   '[1]'::jsonb "values", study_id, participant_id, random_device_id FROM devices
        """, sample.id, sample.timestamp, sample.timezone)
        sql.execute("""
            CREATE TABLE v17_sensor_evidence AS
            SELECT 1 source_row_id, 1 first_row_id, 0 original_position, 1 sample_count, $stream stream_id,
                   u.upload_id, b.build_id, sha256(record_send(v)) source_sha256,
                   sha256(record_send(u)) receipt_sha256, sha256(record_send(b)) build_sha256
            FROM chronicle_v17.android_sensor_data v CROSS JOIN uploads u CROSS JOIN builds b
            WHERE u.upload_id = $receipt
        """)
    }

    private fun checkRetries(writer: StorageIngest, sample: AndroidSensorSample, receipt: Long) {
        fun upload(row: AndroidSensorSample) = writer.sensorSamples(listOf(row), 1)
        fun reject(row: AndroidSensorSample) {
            val failure = assertThrows(UploadRowRejectedException::class.java) { upload(row) }
            assertEquals(UploadRowRejectionReason.CONTENT_DIFFERS, failure.rejectedRows.single().reason)
            assertEquals(row.id.toString(), failure.rejectedRows.single().id)
        }
        val local = sample.timestamp.withOffsetSameInstant(ZoneOffset.ofHours(-5))
        assertEquals(1, upload(sample))
        assertEquals(1, upload(sample.copy(timestamp = local.withNano(123456500))))
        reject(sample.copy(timestamp = local.withNano(123456499)))
        reject(sample.copy(timestamp = sample.timestamp.plusNanos(1000)))
        reject(sample.copy(timezone = "America/Winnipeg"))
        reject(sample.copy(x = 2f, values = listOf(2f)))
        val fresh = sample.copy(id = UUID.randomUUID())
        assertEquals(1, upload(fresh))
        assertEquals(1, upload(fresh))
        reject(fresh.copy(timestamp = local))
        reject(fresh.copy(timestamp = sample.timestamp.plusNanos(1000)))
        assertEquals(listOf(1, 0, 0, 1, 0), writer.query("SELECT records_stored FROM uploads ORDER BY upload_id") { it.getInt(1) })
        assertEquals(listOf(sample.id), writer.query("""
            SELECT sample_id FROM historical_sensor_samples JOIN android_sensor_bursts
                USING (stream_id, capture_seq, study_key, burst_start, received_at)
            WHERE upload_id = ? AND source_row_id = 1 AND offset_seconds = -18000
              AND burst_start = '2026-07-01T12:00:00.123457Z'
        """, receipt) { it.getObject(1, UUID::class.java) })
    }
}
