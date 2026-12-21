package com.openlattice.chronicle.services.upload

import com.openlattice.chronicle.testing.queryFixture
import com.openlattice.chronicle.collection.AndroidReleaseDiagnostics
import com.openlattice.chronicle.collection.AndroidUploadDiagnosticEvent
import com.openlattice.chronicle.collection.CollectionPlatform
import com.openlattice.chronicle.collection.IosUploadDiagnostics
import com.openlattice.chronicle.collection.UploadReleaseSpan
import com.openlattice.chronicle.services.studies.CollectionHaltedException
import com.openlattice.chronicle.services.upload.StorageIngestFixtures.fixture
import com.openlattice.chronicle.services.upload.StorageIngestFixtures.releaseSpan
import java.sql.Statement
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows

/** Diagnostic upload retries run inside [StorageIngestTest.uploadsFixturesAndRejectsChangedRetries]. */
internal object StorageIngestDiagnosticChecks {
    fun checkIosDiagnostics(sql: Statement, writer: () -> StorageIngest, service: UploadDiagnosticsUploadService) {
        val batch = fixture<IosUploadDiagnostics>("ios-upload-diagnostics")
        val event = batch.events.single()
        val counter = batch.lossCounts.single()
        fun upload(data: IosUploadDiagnostics) = service.uploadIos(writer(), data)
        assertThrows(CollectionHaltedException::class.java) { upload(batch) }
        sql.execute("UPDATE devices SET device_type = 'Ios', activated_at = '2026-06-01T00:00:00Z'")
        repeat(2) { assertEquals(setOf(event.id), upload(batch).acceptedIds) }
        val changed = event.copy(count = 9)
        val overlapping = event.copy(id = IngestRow("overlap", event.firstOccurredAt).recordId(),
            lastOccurredAt = event.lastOccurredAt.minusNanos(1))
        for (bad in listOf(changed, overlapping)) {
            val error = assertThrows(UploadRowRejectedException::class.java) { upload(batch.copy(events = listOf(bad))) }
            assertEquals(bad.id.toString(), error.rejectedRows.single().id)
        }
        val exit = event.copy(id = IngestRow("exit-memory", event.firstOccurredAt.plusNanos(1000)).recordId(),
            firstOccurredAt = event.firstOccurredAt.plusNanos(1000), issueCode = "PROCESS_EXIT", exitReason = "MEMORY_RESOURCE_LIMIT")
        assertEquals(setOf(exit.id), upload(batch.copy(events = listOf(exit), lossCounts = emptyList())).acceptedIds)
        val otherReason = exit.copy(id = IngestRow("exit-watchdog", exit.firstOccurredAt).recordId(), exitReason = "APP_WATCHDOG")
        assertEquals(setOf(otherReason.id), upload(batch.copy(events = listOf(otherReason), lossCounts = emptyList())).acceptedIds)
        val sameReason = otherReason.copy(id = IngestRow("exit-memory-2", exit.firstOccurredAt).recordId(), exitReason = exit.exitReason)
        val error = assertThrows(UploadRowRejectedException::class.java) {
            upload(batch.copy(events = listOf(sameReason), lossCounts = emptyList()))
        }
        assertEquals(sameReason.id.toString(), error.rejectedRows.single().id)
        val newer = counter.copy(counterSequence = 2, lossCount = 10)
        upload(batch.copy(events = emptyList(), lossCounts = listOf(newer)))
        upload(batch)
        assertThrows(UploadRowRejectedException::class.java) { upload(batch.copy(lossCounts = listOf(newer.copy(lossCount = 11)))) }
        sql.executeQuery("SELECT loss_count, counter_sequence FROM upload_loss_counts").use {
            check(it.next())
            assertEquals(10L, it.getLong(1))
            assertEquals(2L, it.getLong(2))
            check(!it.next())
        }
        sql.executeQuery(
            "SELECT occurrence_count FROM upload_diagnostics JOIN uploads USING (upload_id) WHERE family = 26 AND exit_reason IS NULL",
        ).use {
            check(it.next())
            assertEquals(event.count, it.getInt(1))
            check(!it.next())
        }
        checkIosReleaseSpans(sql, writer, service, batch)
    }

    private fun checkIosReleaseSpans(
        sql: Statement, writer: () -> StorageIngest, service: UploadDiagnosticsUploadService, batch: IosUploadDiagnostics,
    ) {
        val event = batch.events.single()
        fun upload(data: IosUploadDiagnostics) = service.uploadIos(writer(), data)
        sql.execute("""
            RESET ROLE;
            ALTER TABLE studies ADD COLUMN lifecycle_status text DEFAULT 'ACTIVE', ADD COLUMN collection_closed_at timestamptz,
                ADD COLUMN closed_capture_windows tstzmultirange DEFAULT '{}';
            ALTER TABLE study_participants ADD COLUMN closed_capture_windows tstzmultirange DEFAULT '{}',
                ADD COLUMN capture_cutoff_at timestamptz;
            CREATE TABLE study_limits (study_id uuid, study_ends_at timestamptz, data_expires_at timestamptz);
            GRANT SELECT ON study_limits TO chronicle_app;
            SET LOCAL ROLE chronicle_app;
        """)
        val span = sql.executeQuery("SELECT system_identifier, timeline, current_lsn::text FROM public.chronicle_coverage()").use {
            check(it.next())
            releaseSpan().copy(acceptSystemIdentifier = it.getLong(1).toULong().toString(),
                acceptTimeline = it.getInt(2), acceptMark = it.getString(3))
        }
        val mixed = batch.copy(releaseSpans = listOf(span))
        repeat(2) { assertEquals(setOf(event.id, span.id), upload(mixed).acceptedIds) }
        sql.executeQuery("SELECT count(*), sum(records_stored), sum(records_duplicate) FROM uploads WHERE family=26 AND records_sent=2").use {
            check(it.next())
            assertEquals(listOf(2, 1, 3), (1..3).map(it::getInt))
        }
        val changedSpan = assertThrows(UploadRowRejectedException::class.java) {
            upload(mixed.copy(releaseSpans = listOf(span.copy(rowCount = 3))))
        }
        assertEquals(span.id.toString(), changedSpan.rejectedRows.single().id)
        assertThrows(UploadRowRejectedException::class.java) {
            upload(mixed.copy(releaseSpans = listOf(span.copy(source = "ios_healthkit"))))
        }
        sql.executeQuery("SELECT row_count, released_ns, verdict FROM release_spans").use {
            check(it.next())
            assertEquals(2, it.getInt(1))
            assertEquals(123, it.getInt(2))
            check(it.getObject(3) == null && !it.next())
        }
        val cutoff = event.firstOccurredAt.plusMinutes(5)
        fun afterPurge(data: IosUploadDiagnostics) = writer().persistDiagnostics(CollectionPlatform.ios, data.events,
            data.lossCounts, data.releaseSpans, event.firstOccurredAt, cutoff)
        assertThrows(UploadRowRejectedException::class.java) { afterPurge(batch) }
        val discarded = afterPurge(mixed.copy(lossCounts = emptyList()))
        assertEquals(setOf(event.id, span.id), discarded.discardedIds)
        checkAndroidRelease(sql, writer, service, span)
    }

    private fun checkAndroidRelease(
        sql: Statement, writer: () -> StorageIngest, service: UploadDiagnosticsUploadService, proof: UploadReleaseSpan,
    ) {
        val fixture = fixture<AndroidReleaseDiagnostics>("android-release-diagnostics")
        val span = fixture.releaseSpans.single().copy(acceptMark = proof.acceptMark, acceptTimeline = proof.acceptTimeline,
            acceptSystemIdentifier = proof.acceptSystemIdentifier, coveredThroughAtRelease = null)
        val batch = fixture.copy(releaseSpans = listOf(span))
        fun upload(data: AndroidReleaseDiagnostics) = service.uploadAndroidRelease(writer(), data)
        assertThrows(CollectionHaltedException::class.java) { upload(batch) }
        sql.execute("UPDATE devices SET device_type = 'Android' WHERE device_id = ${writer().device}")
        repeat(2) { assertEquals(setOf(span.id), upload(batch).acceptedIds) }
        assertEquals(emptySet<UUID>(), upload(batch.copy(releaseSpans = emptyList())).acceptedIds)
        val changed = assertThrows(UploadRowRejectedException::class.java) {
            upload(batch.copy(releaseSpans = listOf(span.copy(rowCount = span.rowCount + 1))))
        }
        assertEquals(span.id.toString(), changed.rejectedRows.single().id)
        sql.executeQuery("""
            SELECT c.loss_count, r.row_count, b.platform, d.name FROM release_spans r
            JOIN uploads u USING (upload_id) JOIN streams s ON s.stream_id = r.stream_id
            JOIN sources d ON d.source_id = s.source_id JOIN builds b ON b.build_id = r.build_id
            JOIN upload_loss_counts c ON c.device_id = s.device_id AND c.source_id = r.source_id
            WHERE u.family = 27
        """).use {
            check(it.next())
            assertEquals(batch.lossCounts.single().lossCount, it.getLong(1))
            assertEquals(span.rowCount, it.getInt(2))
            assertEquals("android", it.getString(3))
            assertEquals("android_upload_diagnostics", it.getString(4))
            check(!it.next())
        }
    }

    fun checkDiagnosticRetries(
        sql: Statement, writer: () -> StorageIngest, service: UploadDiagnosticsUploadService,
    ) {
        // The fixture holds one row per issue code; its first (an HTTP failure) is the one retried here.
        val fixtureRows = fixture<Array<AndroidUploadDiagnosticEvent>>("android-upload-diagnostics")
        val base = fixtureRows.first()
        fun upload(vararg events: AndroidUploadDiagnosticEvent) = service.uploadModern(writer(), events.toList())
        val newer = base.copy(count = 5, httpStatus = 502, errorType = "ServerFailure")
        upload(newer)
        upload(newer)
        upload(base)
        val other = base.copy(id = IngestRow("native", base.firstOccurredAt).recordId().toString())
        upload(other)
        val moved = other.firstOccurredAt.plusSeconds(1)
        for (bad in listOf(
            other.copy(firstOccurredAt = moved, lastOccurredAt = moved),
            other.copy(issueCode = "TIMEOUT"), other.copy(moduleFamily = "BATTERY"),
            other.copy(day = other.day.plusDays(1)), other.copy(httpStatus = 501)
        )) {
            val failure = assertThrows(UploadRowRejectedException::class.java) { upload(newer.copy(count = 8), bad) }
            assertEquals(other.id, failure.rejectedRows.single().id)
        }
        sql.executeQuery(
            "SELECT occurrence_count, http_status, error_type FROM upload_diagnostics WHERE http_status IS NOT NULL ORDER BY upload_id",
        ).use { rows ->
            val values = buildList { while (rows.next()) add(Triple(rows.getInt(1), rows.getInt(2), rows.getString(3))) }
            assertEquals(listOf(Triple(5, 502, "ServerFailure"), Triple(base.count, base.httpStatus, null)), values)
        }
        sql.executeQuery("SELECT count(*), sum(records_stored) FROM uploads WHERE family = 24").use { rows ->
            check(rows.next())
            assertEquals(6, rows.getInt(1))
            assertEquals(2 + fixtureRows.size - 1, rows.getInt(2))
        }
        val gap = base.copy(id = UUID.randomUUID().toString(), moduleFamily = "USAGE_LIFECYCLE",
            issueCode = "USAGE_HISTORY_EXPIRED", count = 1, httpStatus = null, errorType = null,
            lastOccurredAt = base.firstOccurredAt.plusDays(1), day = base.day.plusDays(11))
        repeat(2) { assertEquals(setOf(UUID.fromString(gap.id)), upload(gap).acceptedIds) }
        sql.queryFixture("""
            SELECT issue_code, first_occurred_at, last_occurred_at, diagnostic_day, occurrence_count
            FROM export_upload_diagnostics WHERE event_id = ?
        """, gap.id) { rows ->
            check(rows.next())
            assertEquals(gap.issueCode, rows.getString(1))
            assertEquals(gap.firstOccurredAt.toInstant(), rows.getTimestamp(2).toInstant())
            assertEquals(gap.lastOccurredAt.toInstant(), rows.getTimestamp(3).toInstant())
            assertEquals(gap.day.toString(), rows.getString(4))
            assertEquals(1, rows.getInt(5))
            check(!rows.next())
        }
        sql.executeQuery("SELECT count(*) FROM upload_loss_counts WHERE reason = 8").use { rows ->
            check(rows.next())
            assertEquals(0, rows.getInt(1))
        }
    }
}
