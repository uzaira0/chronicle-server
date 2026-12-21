package com.openlattice.chronicle.storage

import com.openlattice.chronicle.android.RejectedUploadRow
import com.openlattice.chronicle.android.UploadRowRejectionReason.CONTENT_DIFFERS
import com.openlattice.chronicle.android.UploadRowRejectionReason.CUTOFF_UNRESOLVED
import com.openlattice.chronicle.services.studies.CollectionUploadRequest
import com.openlattice.chronicle.services.upload.UploadRowRejectedException
import java.sql.Connection
import java.sql.ResultSet
import com.openlattice.chronicle.util.SqlFailures
import java.sql.SQLException
import java.time.OffsetDateTime
import java.util.UUID

internal class MissingSensorWeek(val studyKey: Int) : RuntimeException()

internal class SensorBurstWriter(
    private val connection: Connection,
    private val compress: (SensorProjection) -> SensorBurstCodec.Encoded = SensorProjection::compress,
) {
    init {
        check(!connection.autoCommit && connection.transactionIsolation == Connection.TRANSACTION_READ_COMMITTED)
    }

    fun write(
        request: CollectionUploadRequest, rows: List<SensorProjection>,
        sent: Int, revision: Int, bodyBytes: Int, wireBytes: Int,
    ): Int {
        val decision = checkNotNull(request.decisionSeq)
        val (deviceId, studyKey) = lockDevice(request.studyId, request.participantId, request.randomDeviceId)
        val streams = lockStreams(deviceId, rows)
        val fresh = rows.associateByTo(linkedMapOf()) {
            streams.getValue(it.capture.source.id) to it.capture.burst.captureSeq
        }
        check(fresh.size == rows.size)
        removeStored(fresh, studyKey)

        val held = fresh.values.filter { it.replayOnly }.map { RejectedUploadRow(it.capture.id, CUTOFF_UNRESOLVED) }
        if (held.isNotEmpty()) throw UploadRowRejectedException("Sensor cutoff unresolved", rejectedRows = held)

        val uploadId = connection.prepareStatement("""
            INSERT INTO uploads (received_at, device_id, settings_revision, decision_seq, records_sent, records_stored,
                records_duplicate, records_rejected, body_bytes, wire_bytes, family, outcome)
            VALUES (now(), ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, 1) RETURNING upload_id
        """).use { query ->
            query.setInt(1, deviceId)
            query.setInt(2, revision)
            query.setLong(3, decision)
            query.setInt(4, sent)
            query.setInt(5, fresh.size)
            query.setInt(6, rows.size - fresh.size)
            query.setInt(7, sent - rows.size)
            query.setInt(8, bodyBytes)
            query.setInt(9, wireBytes)
            query.executeQuery().use { check(it.next()); it.getLong(1) }
        }
        if (fresh.isNotEmpty()) insert(studyKey, uploadId, fresh.values.toList(), streams)
        return fresh.values.sumOf { it.offsets.size }
    }

    /** Same partition gate as StorageIngest, before touching streams or the other FK targets. */
    private fun lockDevice(study: UUID, participant: String, device: UUID): Pair<Int, Int> = connection.prepareStatement("""
        SELECT device_id, study_key, pg_advisory_xact_lock_shared(83412, 0)
        FROM devices JOIN studies USING (study_id)
        WHERE study_id = ? AND participant_id = ? AND random_device_id = ?
    """).use { query ->
        query.setObject(1, study)
        query.setString(2, participant)
        query.setObject(3, device)
        query.executeQuery().use { result ->
            check(result.next())
            (result.getInt(1) to result.getInt(2)).also { check(!result.next()) }
        }
    }

    /** Drop the captures already stored from [fresh]; a stored capture with different content rejects its row. */
    private fun removeStored(fresh: MutableMap<Pair<Long, Long>, SensorProjection>, studyKey: Int) {
        connection.prepareStatement("""
            SELECT b.*, z.name AS timezone, a.platform, a.distribution, a.version, a.build_number
            FROM android_sensor_bursts b JOIN time_zones z USING (zone_id) JOIN builds a USING (build_id)
            JOIN unnest(?::bigint[], ?::bigint[]) AS incoming(stream_id, capture_seq) USING (stream_id, capture_seq)
            WHERE b.study_key = ?
        """).use { query ->
            query.setObject(1, fresh.keys.map { it.first }.toLongArray())
            query.setObject(2, fresh.keys.map { it.second }.toLongArray())
            query.setInt(3, studyKey)
            query.executeQuery().use { stored -> removeStored(fresh, stored) }
        }
    }

    private fun removeStored(fresh: MutableMap<Pair<Long, Long>, SensorProjection>, stored: ResultSet) {
        while (stored.next()) {
            val key = stored.getLong("stream_id") to stored.getLong("capture_seq")
            val row = checkNotNull(fresh.remove(key)) { "Multiple stored sensor captures for one sequence" }
            difference(row, stored)?.let { row.capture.reject(CONTENT_DIFFERS, it) }
        }
    }

    private fun lockStreams(deviceId: Int, rows: List<SensorProjection>): Map<String, Long> {
        val names = rows.map { it.capture.source.id }.distinct().toTypedArray()
        connection.prepareStatement("""
            INSERT INTO streams (study_id, study_key, participant_id, device_id, source_id)
            SELECT d.study_id, st.study_key, d.participant_id, d.device_id, s.source_id
            FROM devices d JOIN studies st USING (study_id) CROSS JOIN sources s
            WHERE d.device_id = ? AND s.name = ANY(?) AND s.is_active AND s.is_sensor
              AND NOT EXISTS (SELECT FROM streams t WHERE t.device_id = d.device_id AND t.source_id = s.source_id)
            ORDER BY s.source_id ON CONFLICT DO NOTHING
        """).use { query ->
            query.setInt(1, deviceId)
            query.setObject(2, names)
            query.executeUpdate()
        }
        // Separate statement so a waiter sees the preceding commit in its subsequent READ COMMITTED probe.
        return connection.prepareStatement("""
            SELECT name, stream_id, pg_advisory_xact_lock(stream_id)
            FROM streams JOIN sources USING (source_id)
            WHERE device_id = ? AND name = ANY(?) AND is_active AND is_sensor ORDER BY stream_id
        """).use { query ->
            query.setInt(1, deviceId)
            query.setObject(2, names)
            query.executeQuery().use { result ->
                buildMap { while (result.next()) put(result.getString(1), result.getLong(2)) }
                    .also { check(it.size == names.size) }
            }
        }
    }

    private fun difference(row: SensorProjection, stored: ResultSet): String? {
        val capture = row.capture
        val burst = capture.burst
        return when {
            stored.getObject("burst_start", OffsetDateTime::class.java) != capture.start -> "burst_start"
            stored.getObject("burst_end", OffsetDateTime::class.java) != capture.end -> "burst_end"
            stored.getInt("reading_count") != row.offsets.size -> "reading_count"
            stored.getInt("value_count") != row.axes.size -> "value_count"
            stored.getString("timezone") != burst.timezone -> "timezone"
            stored.getInt("offset_seconds") != burst.offsetSeconds -> "offset_seconds"
            stored.getString("platform") != "android" || stored.getString("distribution") != burst.build.distribution ||
                stored.getString("version") != burst.build.version || stored.getString("build_number") != burst.build.buildNumber -> "build"
            !row.matches(stored.getBytes("payload"), stored.getInt("codec")) -> "payload"
            else -> null
        }
    }

    private fun insert(studyKey: Int, uploadId: Long, rows: List<SensorProjection>, streams: Map<String, Long>) {
        val zones = rows.map { it.capture.burst.timezone }.toTypedArray()
        val builds = rows.map { it.capture.burst.build }
        val distributions = builds.map { it.distribution }.toTypedArray()
        val versions = builds.map { it.version }.toTypedArray()
        val numbers = builds.map { it.buildNumber }.toTypedArray()
        insertZonesAndBuilds(zones, distributions, versions, numbers)
        connection.prepareStatement("""
            INSERT INTO android_sensor_bursts (received_at, burst_start, burst_end, upload_id, stream_id, capture_seq,
                zone_id, offset_seconds, build_id, study_key, reading_count, value_count, codec, quality_flags, payload)
            SELECT now(), first_at, last_at, ?, stream_id, seq, zone_id, utc_offset, build_id, ?, samples, axes, codec_id, flags, payload
            FROM unnest(?::int[], ?::timestamptz[], ?::timestamptz[], ?::bigint[], ?::bigint[], ?::text[], ?::int[],
                ?::text[], ?::text[], ?::text[], ?::int[], ?::int[], ?::int[], ?::bytea[])
                AS r(codec_id,first_at,last_at,stream_id,seq,name,utc_offset,distribution,version,build_number,samples,axes,flags,payload)
            JOIN time_zones USING (name)
            JOIN builds USING (distribution,version,build_number) WHERE platform = 'android'
        """).use { query ->
            query.setLong(1, uploadId)
            query.setInt(2, studyKey)
            val encoded = rows.map(compress)
            query.setObject(3, encoded.map { it.codec }.toIntArray())
            query.setObject(4, rows.map { it.capture.start.toString() }.toTypedArray())
            query.setObject(5, rows.map { it.capture.end.toString() }.toTypedArray())
            query.setObject(6, rows.map { streams.getValue(it.capture.source.id) }.toLongArray())
            query.setObject(7, rows.map { it.capture.burst.captureSeq }.toLongArray())
            query.setObject(8, zones)
            query.setObject(9, rows.map { it.capture.burst.offsetSeconds }.toIntArray())
            query.setObject(10, distributions)
            query.setObject(11, versions)
            query.setObject(12, numbers)
            query.setObject(13, rows.map { it.offsets.size }.toIntArray())
            query.setObject(14, rows.map { it.axes.size }.toIntArray())
            query.setObject(15, rows.map { it.flags }.toIntArray())
            query.setObject(16, encoded.map { it.payload }.toTypedArray())
            try {
                check(query.executeUpdate() == rows.size)
            } catch (failure: SQLException) {
                if (failure.sqlState == "23514" && failure.message.orEmpty().contains("no partition of relation")) {
                    throw MissingSensorWeek(studyKey)
                }
                throw SqlFailures.sanitize(failure)
            }
        }
    }

    private fun insertZonesAndBuilds(
        zones: Array<String>, distributions: Array<String>, versions: Array<String>, numbers: Array<String>,
    ) {
        connection.prepareStatement("""
            INSERT INTO time_zones (name)
            SELECT DISTINCT name FROM unnest(?::text[]) AS z(name)
            WHERE NOT EXISTS (SELECT FROM time_zones t WHERE t.name = z.name)
            ORDER BY name ON CONFLICT DO NOTHING
        """).use { query ->
            query.setObject(1, zones)
            query.executeUpdate()
        }
        connection.prepareStatement("""
            INSERT INTO builds (platform, distribution, version, build_number)
            SELECT DISTINCT 'android', d, v, n FROM unnest(?::text[], ?::text[], ?::text[]) AS b(d,v,n)
            WHERE NOT EXISTS (SELECT FROM builds WHERE platform = 'android' AND distribution = d AND version = v AND build_number = n)
            ORDER BY d,v,n ON CONFLICT DO NOTHING
        """).use { query ->
            query.setObject(1, distributions)
            query.setObject(2, versions)
            query.setObject(3, numbers)
            query.executeUpdate()
        }
    }
}
