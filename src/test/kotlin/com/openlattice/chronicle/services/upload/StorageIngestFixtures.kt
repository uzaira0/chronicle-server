package com.openlattice.chronicle.services.upload

import com.geekbeast.mappers.mappers.ObjectMappers
import com.openlattice.chronicle.collection.UploadReleaseSpan
import java.io.File
import java.sql.Statement
import java.time.OffsetDateTime

/** Payload fixtures and shared conversion setup for [StorageIngestTest] and its check objects. */
internal object StorageIngestFixtures {
    val mapper = ObjectMappers.newJsonMapper()

    inline fun <reified T> fixture(name: String): T =
        mapper.readValue(File("../chronicle-models/fixtures/payloads/$name/valid.json"), T::class.java)

    fun releaseSpan(): UploadReleaseSpan {
        val at = OffsetDateTime.parse("2026-07-01T02:00:00.000000123Z")
        return UploadReleaseSpan(IngestRow("span", at).recordId(), at, at.minusHours(2), at.minusHours(1),
            "ios_screen_time", 2, "0/20", "123", 1)
    }

    fun installConversionView(sql: Statement) {
        // Populate the identity columns consumed by the real conversion view, without archive access.
        sql.execute("""
            RESET ROLE;
            CREATE SCHEMA chronicle_v17;
            INSERT INTO chronicle_storage_history VALUES ('v17-converted'), ('v17-cutover-approved');
            CREATE TABLE v17_record_identity(stream_id bigint, record_id uuid, original_id text, producer_version text);
            CREATE TABLE v17_diagnostic_identity(stream_id bigint, record_id uuid, event_id text);
            CREATE TABLE v17_usage_identity(stream_id bigint, record_id uuid, client_event_id text);
            CREATE TABLE v17_screen_time_identity(stream_id bigint, record_id uuid, client_record_id uuid,
                had_first_pickup boolean, had_longest_activity boolean, had_screen_time_update boolean);
            INSERT INTO v17_record_identity
                SELECT stream_id, record_id, client_id, '1.0 (7)' FROM client_record_ids
                JOIN ios_battery_readings USING (stream_id, record_id);
            INSERT INTO v17_record_identity
                SELECT stream_id, record_id, client_id, '1.0 (7)' FROM client_record_ids
                JOIN ios_network_path_events USING (stream_id, record_id);
            INSERT INTO v17_diagnostic_identity
                SELECT stream_id, record_id, client_id FROM client_record_ids
                JOIN upload_diagnostics USING (stream_id, record_id);
            INSERT INTO v17_usage_identity
                SELECT stream_id, record_id, client_id FROM client_record_ids
                JOIN android_usage_events USING (stream_id, record_id);
            INSERT INTO v17_screen_time_identity
                SELECT stream_id, record_id, client_id::uuid, first_pickup_at IS NOT NULL,
                    longest_activity_start_at IS NOT NULL, screen_time_updated_at IS NOT NULL FROM client_record_ids
                JOIN ios_screen_time_captures USING (stream_id, record_id);
        """)
        sql.execute(File("src/main/resources/db/storage-transition/exports.sql").readText())
        sql.execute("SET LOCAL ROLE chronicle_app")
    }
}
