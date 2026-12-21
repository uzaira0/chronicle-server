package com.openlattice.chronicle.services

import com.openlattice.chronicle.testing.executeFixture
import com.openlattice.chronicle.testing.queryFixture
import com.geekbeast.configuration.postgres.PostgresFlavor
import com.openlattice.chronicle.collection.AndroidInAppSection
import com.openlattice.chronicle.collection.AndroidNotificationEntry
import com.openlattice.chronicle.collection.AndroidSharedDeviceUseAnswer
import com.openlattice.chronicle.collection.AndroidSystemEvent
import com.openlattice.chronicle.services.download.ServerMadeExports
import com.openlattice.chronicle.services.enrollment.EnrollmentAttemptEndedException
import com.openlattice.chronicle.services.enrollment.EnrollmentService
import com.openlattice.chronicle.services.studies.CollectionUploadRequest
import com.openlattice.chronicle.services.studies.ParticipantAlerts
import com.openlattice.chronicle.services.upload.StorageIngest
import com.openlattice.chronicle.services.upload.UploadRowRejectedException
import com.openlattice.chronicle.services.upload.androidInAppSection
import com.openlattice.chronicle.services.upload.androidNotificationEntry
import com.openlattice.chronicle.services.upload.androidSharedDeviceUse
import com.openlattice.chronicle.services.upload.androidSystemEvent
import com.openlattice.chronicle.sources.SourceDeviceType
import com.openlattice.chronicle.storage.CollectionSettingsRepository
import com.openlattice.chronicle.storage.ParticipantHistoryRepository
import com.openlattice.chronicle.storage.PinnedPlatformConnection
import com.openlattice.chronicle.storage.ResolvedStorage
import com.openlattice.chronicle.storage.StorageResolver
import com.openlattice.chronicle.storage.StudyTeamNotesRepository
import com.openlattice.chronicle.storage.withTransaction
import com.openlattice.chronicle.upgrades.FlywayMigrationService
import com.openlattice.chronicle.study.StudyTeamNoteRequest
import com.openlattice.chronicle.study.DeviceSharingAnswer
import com.openlattice.chronicle.study.SharedDeviceUseAnswer
import com.openlattice.chronicle.study.SilenceFormAnswer
import com.openlattice.chronicle.study.SilenceReason
import com.openlattice.chronicle.study.SilenceFormSetting
import com.openlattice.chronicle.study.StudySettingType
import com.openlattice.chronicle.study.StudySettings
import com.geekbeast.mappers.mappers.ObjectMappers
import com.zaxxer.hikari.HikariDataSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.sql.Connection
import java.sql.Statement
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID

/**
 * run-fresh.sh supplies a disposable encrypted PG19 instance. Each test rolls back its transaction.
 * The application checks cover the separated-types tables, the participant history the server and the status
 * trigger write, the participant limit, the compliance counts, the bundled system apps and the server-made downloads.
 */
class FreshSeparatedTypesTest {
    private val study = UUID.randomUUID()
    private val other = UUID.randomUUID()
    private val phone = UUID.randomUUID()
    private val tablet = UUID.randomUUID()
    private val key = UUID.randomUUID()
    private val enrolledAt = OffsetDateTime.parse("2026-03-02T15:00:00Z")
    private val zone = "America/Santiago"

    @Test fun startupRequiresSeparatedTypesEvenWithTheOriginalPg19Marker() = withFreshStorage { pool, db, sql ->
        PinnedPlatformConnection.pinning(pool, db) {
            val resolver = mock<StorageResolver>()
            whenever(resolver.getBootstrapStorage()).thenReturn(PinnedPlatformConnection.resolve(pool))
            val startup = FlywayMigrationService(resolver, emptyList())
            startup.migrate()
            for (change in listOf(
                "ALTER TABLE public.android_usage_events RENAME COLUMN service_class TO missing_service_class",
                "ALTER TABLE public.android_system_events RENAME TO missing_system_events",
                "ALTER VIEW public.export_ios_screen_time_usage RENAME COLUMN selection_changed_at TO missing_change",
            )) {
                savepoint(db) {
                    sql.execute(change)
                    val refusal = assertThrows(IllegalStateException::class.java) { startup.migrate() }
                    assertTrue(refusal.message.orEmpty().contains("fresh installation"))
                }
            }
            startup.migrate()
        }
    }

    private fun withFreshStorage(test: (HikariDataSource, Connection, Statement) -> Unit) {
        val port = System.getenv("STORAGE_FRESH_PORT")
        assumeNotNull(port)
        HikariDataSource().use { pool ->
            pool.jdbcUrl = "jdbc:postgresql://127.0.0.1:${port.toInt()}/chronicle_fresh"
            pool.username = "fresh_owner"
            pool.password = System.getenv("POSTGRES_PASSWORD")
            pool.maximumPoolSize = 1
            pool.connection.use { db ->
                db.withTransaction(rollbackOnSuccess = true) {
                    db.createStatement().use { sql -> test(pool, db, sql) }
                }
            }
        }
    }

    private fun withSeededStudy(test: (Statement, StorageResolver) -> Unit) = withFreshStorage { pool, db, sql ->
        PinnedPlatformConnection.pinning(pool, db) {
            val source = PinnedPlatformConnection.resolve(pool)
            val resolver = mock<StorageResolver>()
            whenever(resolver.getPlatformStorage()).thenReturn(source)
            whenever(resolver.getPlatformReadStorage()).thenReturn(source)
            whenever(resolver.resolveAndGetFlavor(study)).thenReturn(ResolvedStorage(PostgresFlavor.VANILLA, source))
            seed(sql)
            test(sql, resolver)
        }
    }

    @Test fun separatedTypesHistoryLimitsAndServerMadeDownloads() = withSeededStudy { sql, resolver ->
        systemApps(sql, resolver)
        history(sql)
        phoneSettings(sql)
        participantLimit(sql)
        complianceCounts(sql, resolver)
        separatedUploads(sql)
        serverMade(sql, resolver)
    }

    @Test fun futureSharingAnswerCannotOverrideALaterCorrectionFromTheSamePhone() = withSeededStudy { sql, resolver ->
        val repository = ParticipantHistoryRepository(sql.connection)
        val exports = ServerMadeExports(resolver)
        val stale = DeviceSharingAnswer(true, OffsetDateTime.now().plusYears(5).withNano(0))
        val corrected = enrolledAt.plusHours(1)
        repository.recordDeviceSharing(study, "p1", phone, stale)
        val scope = ServerMadeExports.Scope(study, setOf("p1"), enrolledAt, stale.answeredAt.plusDays(1), ZoneOffset.UTC)
        val first = exports.deviceSharing(scope, typed = true).single()
        assertEquals("Shared", first["sharing_status"])
        assertTrue((first["answered_at"] as OffsetDateTime).isBefore(stale.answeredAt))
        repository.recordDeviceSharing(study, "p1", phone, DeviceSharingAnswer(false, corrected))
        repository.recordDeviceSharing(study, "p1", phone, stale)
        // The phone was shared earlier in a wider period. At and after the correction only "No" stands.
        assertEquals("Shared", exports.deviceSharing(scope, typed = true).single()["sharing_status"])
        for (start in listOf(corrected, stale.answeredAt)) {
            val row = exports.deviceSharing(scope.copy(start = start), typed = true).single()
            assertEquals("Non-Shared", row["sharing_status"])
            assertEquals(corrected, row["answered_at"])
        }
        assertEquals(2L, count(sql, "SELECT count(*) FROM participant_history WHERE study_id=? AND event_kind='SHARED_DEVICE'", study))
        assertEquals(1L, count(sql, "SELECT count(*) FROM participant_history WHERE study_id=? AND occurred_at=?", study, stale.answeredAt))

        val next = corrected.plusHours(1)
        repeat(2) { repository.recordDeviceSharing(study, "p1", phone, DeviceSharingAnswer(true, next)) }
        val history = exports.participantHistory(scope.copy(start = next, end = next.plusHours(1)), typed = true)
        val change = history.single { it["event_kind"] == "SHARED_DEVICE" }
        assertEquals("Non-Shared", change["value_before"])
        assertEquals("Shared", change["value_after"])

        // A delayed answer from another phone does not replace the participant's later answer.
        repository.recordDeviceSharing(study, "p1", UUID.randomUUID(), DeviceSharingAnswer(false, corrected.plusMinutes(10)))
        val last = next.plusHours(1)
        repository.recordDeviceSharing(study, "p1", phone, DeviceSharingAnswer(false, last))
        assertEquals("Shared", string(sql, "SELECT value_before FROM participant_history WHERE study_id=? " +
            "AND event_kind='SHARED_DEVICE' AND occurred_at=?", study, last))
    }

    @Test fun sameSecondCorrectionSupersedesTheServersMorePreciseEnrollmentTime() = withSeededStudy { sql, resolver ->
        val repository = ParticipantHistoryRepository(sql.connection)
        val enrollment = enrolledAt.plusNanos(800_000_000)
        repository.recordSharedDevice(study, "p1", phone, SourceDeviceType.Ios, true, enrollment)
        repository.recordDeviceSharing(study, "p1", phone, DeviceSharingAnswer(false, enrolledAt))
        val exports = ServerMadeExports(resolver)
        val scope = ServerMadeExports.Scope(study, setOf("p1"), enrollment.plusSeconds(1), enrollment.plusDays(1), ZoneOffset.UTC)
        assertEquals("Non-Shared", exports.deviceSharing(scope, typed = true).single()["sharing_status"])
        assertEquals(1L, count(sql, "SELECT count(*) FROM participant_history WHERE study_id='$study' AND event_kind='SHARED_DEVICE' " +
            "AND occurred_at='$enrolledAt' AND value_after='Non-Shared'"))
    }

    @Test fun futureSharingUsesServerTimeWithoutReorderingLateAnswersFromOtherPhones() = withSeededStudy { sql, resolver ->
        val at = enrolledAt.plusHours(1)
        val another = UUID.randomUUID()
        sql.execute("""
            INSERT INTO participant_history(study_id, participant_id, random_device_id, occurred_at, recorded_at, event_kind, value_after)
            VALUES ('$study', 'p1', '$phone', '${at.plusNanos(200000000)}', '$at', 'SHARED_DEVICE', 'Shared'),
                   ('$study', 'p1', '$another', '${at.minusMinutes(1)}', '${at.plusNanos(50000000)}', 'SHARED_DEVICE', 'Non-Shared'),
                   ('$study', 'p1', '$phone', '${at.plusNanos(700000000)}', '${at.plusNanos(500000000)}', 'SHARED_DEVICE', 'Non-Shared'),
                   ('$study', 'p1', '$phone', '${at.plusSeconds(1)}', '${at.plusSeconds(2)}', 'SHARED_DEVICE', 'Shared'),
                   ('$study', 'p1', '$another', '${at.plusSeconds(1)}', '${at.plusSeconds(3)}', 'SHARED_DEVICE', 'Non-Shared')
        """)
        val exports = ServerMadeExports(resolver)
        fun status(start: OffsetDateTime, end: OffsetDateTime): Any? {
            val scope = ServerMadeExports.Scope(study, setOf("p1"), start, end, ZoneOffset.UTC)
            return exports.deviceSharing(scope, typed = true).single()["sharing_status"]
        }
        assertEquals("Non-Shared", status(at.minusSeconds(30), at))
        assertEquals("Shared", status(at, at.plusNanos(100000000)))
        assertEquals("Shared", status(at, at.plusSeconds(1)))
        assertEquals("Non-Shared", status(at.plusNanos(500000000), at.plusSeconds(1)))
        assertEquals("Shared", status(at.plusNanos(500000000), at.plusSeconds(4)))
        assertEquals("Non-Shared", status(at.plusSeconds(1), at.plusSeconds(4)))
    }

    private fun seed(sql: Statement) {
        sql.execute("""
            SET LOCAL app.is_admin = 'true';
            INSERT INTO studies (study_id, title) VALUES ('$study', 'Separated types'), ('$other', 'Other study');
            INSERT INTO study_limits (study_id, data_retention) VALUES ('$study', '{}'::jsonb), ('$other', '{}'::jsonb);
            WITH candidate AS (INSERT INTO candidates (candidate_id) SELECT gen_random_uuid() FROM generate_series(1, 4)
                               RETURNING candidate_id),
                 numbered AS (SELECT candidate_id, row_number() OVER () AS n FROM candidate)
            INSERT INTO study_participants (study_id, participant_id, candidate_id, participation_status)
            SELECT '$study', 'p' || n, candidate_id, 'ENROLLED' FROM numbered;
            INSERT INTO devices (study_id, participant_id, random_device_id, device_type, source_device, model, activated_at)
            VALUES ('$study', 'p1', '$phone', 'Android', '{}', NULL, '$enrolledAt'),
                   ('$study', 'p2', '$tablet', 'Android', '{}', 'SM-X210', '$enrolledAt');
            INSERT INTO api_keys (key_id, study_id, key_hash, key_prefix, scope, created_by, expires_at, participant_id, random_device_id)
            VALUES ('$key', '$study', repeat('e', 64), 'test', 'WRITE', 'fixture', now() + interval '1 day', 'p1', '$phone');
            INSERT INTO participant_collection_acknowledgment
                (id, study_id, participant_id, source_random_device_id, acknowledged_modules, acknowledged_at, settings_version,
                 received_at, evidence_access_code_id, evidence_api_key_id, decision_seq, platform, build, receipt_provenance,
                 collection_trigger)
            VALUES (gen_random_uuid(), '$study', 'p1', '$phone', '["android_usage_events"]', '$enrolledAt', 1, '$enrolledAt',
                    gen_random_uuid(), '$key', 1, 'android', 'open', 1, 'ENROLLMENT');
            SELECT chronicle_sensor_partitions_prepare(study_key, now()) FROM studies WHERE study_id = '$study';
            SET LOCAL app.authorized_studies = '$study,$other';
            SET LOCAL app.is_admin = 'false';
            SET LOCAL ROLE chronicle_app;
        """)
    }

    /** The bundled list fills default_filtered_apps; a package added by hand stays through later refreshes. */
    private fun systemApps(sql: Statement, resolver: StorageResolver) {
        sql.execute("INSERT INTO default_filtered_apps (app_package_name) VALUES ('org.example.added') ON CONFLICT DO NOTHING")
        val tasks = ScheduledTasksManager(resolver)
        repeat(2) { tasks.refreshSystemApps() }
        assertTrue(tasks.systemAppPackageNames.containsAll(bundledSystemApps() + "org.example.added"))
        assertEquals(bundledSystemApps().size + 1L,
            count(sql, "SELECT count(*) FROM default_filtered_apps WHERE app_package_name = ANY(ARRAY[" +
                (bundledSystemApps() + "org.example.added").joinToString(",") { "'$it'" } + "])"))
    }

    @Test fun participantHistoryRetriesKeepOneAnswerPerDeviceAndRejectChangedForms() = withFreshStorage { _, db, sql ->
        seed(sql)
        val repository = ParticipantHistoryRepository(db)
        val form = SilenceFormAnswer("form-1", enrolledAt, enrolledAt.plusHours(3), SilenceReason.PHONE_OFF)
        val sharing = DeviceSharingAnswer(true, enrolledAt)
        repeat(2) {
            repository.recordSilenceForm(study, "p1", phone, form)
            repository.recordDeviceSharing(study, "p1", phone, sharing)
        }
        val sameGap = form.copy(silentSince = enrolledAt.withOffsetSameInstant(ZoneOffset.ofHours(-3)))
        repository.recordSilenceForm(study, "p1", phone, sameGap)
        assertEquals(1, historyValues(sql, "p1", "SILENCE_FORM").size)
        assertEquals(1, historyValues(sql, "p1", "SHARED_DEVICE").size)
        for (changed in listOf(form.copy(formId = "x".repeat(129)), form.copy(reason = SilenceReason.LOST), form.copy(detail = "different"),
            form.copy(silentSince = enrolledAt.minusHours(1)), form.copy(answeredAt = enrolledAt.plusHours(4)))) {
            assertThrows(UploadRowRejectedException::class.java) { repository.recordSilenceForm(study, "p1", phone, changed) }
        }
        repository.recordSilenceForm(study, "p2", tablet, form.copy(reason = SilenceReason.LOST))
        repository.recordSilenceForm(study, "p1", phone, form.copy(formId = "form-2"))
        repository.recordDeviceSharing(study, "p1", phone, sharing.copy(sharedDevice = false))
        repository.recordDeviceSharing(study, "p1", phone, sharing.copy(answeredAt = enrolledAt.plusHours(1)))
        repository.recordDeviceSharing(study, "p1", phone, sharing)
        assertEquals(listOf("$enrolledAt|PHONE_OFF", "$enrolledAt|PHONE_OFF"), historyValues(sql, "p1", "SILENCE_FORM"))
        assertEquals(listOf("$enrolledAt|LOST"), historyValues(sql, "p2", "SILENCE_FORM"))
        assertEquals(listOf("|Shared", "Shared|Non-Shared", "Non-Shared|Shared"), historyValues(sql, "p1", "SHARED_DEVICE"))
    }

    private fun history(sql: Statement) {
        // The trigger records each participant's first status and every change of it.
        assertEquals(4L, count(sql, "SELECT count(*) FROM participant_history WHERE study_id = '$study' AND event_kind = 'PARTICIPATION_STATUS'"))
        sql.execute("UPDATE study_participants SET participation_status = 'PAUSED' WHERE study_id = '$study' AND participant_id = 'p1'")
        sql.execute("UPDATE study_participants SET participation_status = 'PAUSED' WHERE study_id = '$study' AND participant_id = 'p1'")
        assertEquals(listOf("|ENROLLED", "ENROLLED|PAUSED"), historyValues(sql, "p1", "PARTICIPATION_STATUS"))
        sql.execute("UPDATE study_participants SET participation_status = 'ENROLLED' WHERE study_id = '$study' AND participant_id = 'p1'")

        val repository = ParticipantHistoryRepository(sql.connection)
        repository.recordSharedDevice(study, "p1", phone, SourceDeviceType.Android, false, enrolledAt)
        repository.recordDeviceSharing(study, "p1", phone, DeviceSharingAnswer(true, enrolledAt.plusDays(2)))
        assertEquals(listOf("|Non-Shared", "Non-Shared|Shared"), historyValues(sql, "p1", "SHARED_DEVICE"))

        repository.recordSilenceForm(study, "p1", phone, SilenceFormAnswer("form-1", enrolledAt.plusDays(3),
            enrolledAt.plusDays(4), SilenceReason.WITH_SOMEONE_ELSE, "at grandma's"))
        assertEquals(listOf("${enrolledAt.plusDays(3)}|WITH_SOMEONE_ELSE: at grandma's"), historyValues(sql, "p1", "SILENCE_FORM"))

        // The first model is only stored; a different one later is a new phone under the same enrollment.
        repository.recordDeviceModel(study, "p1", phone, "Pixel 8")
        repository.recordDeviceModel(study, "p1", phone, "Pixel 8")
        assertEquals(emptyList<String>(), historyValues(sql, "p1", "DEVICE_MODEL"))
        repository.recordDeviceModel(study, "p1", phone, "Pixel 9")
        assertEquals(listOf("Pixel 8|Pixel 9"), historyValues(sql, "p1", "DEVICE_MODEL"))
        assertEquals(1L, count(sql, "SELECT count(*) FROM devices WHERE random_device_id = '$phone' AND model = 'Pixel 9'"))
        // A model name stored at enrollment (an iPhone enrolls as "iPhone") is not a reported model: the first header
        // value replaces it without a history row.
        repository.recordDeviceModel(study, "p2", tablet, "SM-X210N")
        assertEquals(emptyList<String>(), historyValues(sql, "p2", "DEVICE_MODEL"))
        assertEquals(1L, count(sql, "SELECT count(*) FROM devices WHERE random_device_id = '$tablet' AND model = 'SM-X210N'"))
        repository.recordDeviceModel(study, "p2", tablet, "SM-X216B")
        assertEquals(listOf("SM-X210N|SM-X216B"), historyValues(sql, "p2", "DEVICE_MODEL"))

        // Recorded history is never edited.
        assertThrows(java.sql.SQLException::class.java) {
            savepoint(sql.connection) { sql.execute("UPDATE participant_history SET value_after = 'x' WHERE study_id = '$study'") }
        }
    }

    /** The phone settings snapshot carries the SilenceForm length and the Original Chronicle switch the phones need. */
    private fun phoneSettings(sql: Statement) {
        val repository = CollectionSettingsRepository(sql.connection)
        assertEquals(null, repository.forDeviceSnapshot(study)?.silentAfterHours)
        assertEquals(false, repository.forDeviceSnapshot(study)?.originalChronicle)
        val settings = ObjectMappers.getJsonMapper().writeValueAsString(
            StudySettings(mapOf(StudySettingType.SilenceForm to SilenceFormSetting(36),
                StudySettingType.CollectionMode to com.openlattice.chronicle.study.CollectionModeSetting(
                    com.openlattice.chronicle.study.CollectionPreset.ORIGINAL_CHRONICLE))),
        )
        sql.connection.prepareStatement("UPDATE studies SET settings = ?::jsonb WHERE study_id = ?").use {
            it.setString(1, settings)
            it.setObject(2, study)
            it.executeUpdate()
        }
        assertEquals(36, repository.forDeviceSnapshot(study)?.silentAfterHours)
        assertEquals(true, repository.forDeviceSnapshot(study)?.originalChronicle)
    }

    private fun participantLimit(sql: Statement) {
        // No limit: nobody is refused.
        EnrollmentService.requireParticipantLimit(sql.connection, study, "p3")
        sql.executeFixture("UPDATE study_limits SET participant_limit = 2 WHERE study_id = ?", study)
        val refused = assertThrows(EnrollmentAttemptEndedException::class.java) {
            EnrollmentService.requireParticipantLimit(sql.connection, study, "p3")
        }
        assertEquals(com.openlattice.chronicle.generated.EnrollmentAttemptContracts.PARTICIPANT_LIMIT_REACHED_CODE, refused.code)
        // A participant already holding a device may add another; a withdrawn one frees the place.
        EnrollmentService.requireParticipantLimit(sql.connection, study, "p1")
        sql.executeFixture(
            "UPDATE study_participants SET participation_status = 'NOT_ENROLLED' WHERE study_id = ? AND participant_id = 'p2'", study,
        )
        EnrollmentService.requireParticipantLimit(sql.connection, study, "p3")
        sql.executeFixture(
            "UPDATE study_participants SET participation_status = 'ENROLLED' WHERE study_id = ? AND participant_id = 'p2'", study,
        )
        sql.executeFixture("UPDATE study_limits SET participant_limit = NULL WHERE study_id = ?", study)
        assertThrows(java.sql.SQLException::class.java) {
            savepoint(sql.connection) { sql.executeFixture("UPDATE study_limits SET participant_limit = 0 WHERE study_id = ?", study) }
        }
    }

    private fun complianceCounts(sql: Statement, resolver: StorageResolver) {
        sql.execute("""
            RESET ROLE;
            SET LOCAL app.is_admin = 'true';
            INSERT INTO participant_alerts (study_id, participant_id, kind, first_seen_at, last_seen_at, details)
            VALUES ('$study', 'p1', 'NO_RECENT_DATA', now(), now(), '[]'), ('$study', 'p1', 'NOT_ENROLLED', now(), now(), '[]'),
                   ('$study', 'p2', 'NO_RECENT_DATA', now(), now(), '[]'), ('$study', 'p3', 'NO_RECENT_DATA', now(), now(), '[]');
            UPDATE participant_alerts SET acknowledged_at = now(), acknowledged_by = 'researcher'
            WHERE study_id = '$study' AND participant_id = 'p2';
            UPDATE participant_alerts SET cleared_at = now() WHERE study_id = '$study' AND participant_id = 'p3';
            SET LOCAL app.is_admin = 'false';
            SET LOCAL ROLE chronicle_app;
        """)
        assertEquals(mapOf(study to 1, other to 0), ParticipantAlerts(resolver).counts(listOf(study, other)))
        assertEquals(emptyMap<UUID, Int>(), ParticipantAlerts(resolver).counts(emptyList()))
    }

    /** Each new family has its own table and download view. */
    private fun separatedUploads(sql: Statement) {
        val writer = StorageIngest(sql.connection, CollectionUploadRequest(study, "p1", phone, null, null), 300, 200)
        val at = enrolledAt.plusHours(1)
        assertEquals(1, writer.androidSystemEvent(listOf(AndroidSystemEvent(UUID.randomUUID(), 15, "Screen Interactive",
            "android", at, zone, usageIdentityVersion = 2, uncertainReread = false))))
        assertEquals(1, writer.androidInAppSection(listOf(AndroidInAppSection(UUID.randomUUID(), "org.example", 1, at, zone,
            "org.example.MainActivity"))))
        assertEquals(1, writer.androidSharedDeviceUse(listOf(AndroidSharedDeviceUseAnswer(UUID.randomUUID(), at, at.plusMinutes(1),
            SharedDeviceUseAnswer.SOMEONE_ELSE, at.plusMinutes(1), at.plusMinutes(30), zone))))
        assertEquals(1, writer.androidNotificationEntry(listOf(AndroidNotificationEntry(UUID.randomUUID(), "org.example", "Example",
            "Notification Seen", 10, at, zone, usageIdentityVersion = 2, uncertainReread = false))))
        for (view in listOf("export_android_system_events", "export_android_in_app_sections", "export_android_shared_device_use",
            "export_android_notifications")) {
            assertEquals(view, 1L, count(sql, "SELECT count(*) FROM $view WHERE study_id = '$study' AND participant_id = 'p1'"))
        }
        assertEquals("Someone Else", string(sql, "SELECT answer FROM export_android_shared_device_use WHERE study_id = ?", study))
    }

    private fun serverMade(sql: Statement, resolver: StorageResolver) {
        sql.execute("""
            INSERT INTO server_availability (run_id, started_at, ended_at, detail)
            VALUES (gen_random_uuid(), '${enrolledAt.minusHours(2)}', '${enrolledAt.minusHours(1)}', NULL),
                   (gen_random_uuid(), '${enrolledAt}', '${enrolledAt.plusHours(1)}', NULL);
        """)
        val notes = StudyTeamNotesRepository(sql.connection)
        val call = notes.create(study, "p1", StudyTeamNoteRequest("Called; phone was off", LocalDate.parse("2026-03-03")), "researcher-1")
        val visit = notes.create(study, "p1", StudyTeamNoteRequest("Home visit", LocalDate.parse("2026-03-20")), "researcher-1")
        val dropped = notes.create(study, "p1", StudyTeamNoteRequest("Wrong participant", LocalDate.parse("2026-03-04")), "researcher-1")
        assertEquals(listOf(call, dropped, visit), notes.list(study, "p1"))
        val edited = checkNotNull(notes.update(study, "p1", call.noteId,
            StudyTeamNoteRequest("Called twice; phone was off", LocalDate.parse("2026-03-04")), "researcher-2"))
        assertEquals(listOf("researcher-1", "researcher-2"), listOf(edited.writtenBy, edited.editedBy))
        assertTrue(edited.editedAt != null && call.editedAt == null)
        // A note id is found only under its own study and participant.
        assertEquals(null, notes.update(study, "p2", call.noteId, StudyTeamNoteRequest("x", LocalDate.parse("2026-03-04")), "r"))
        assertEquals(false, notes.delete(other, "p1", dropped.noteId))
        assertEquals(true, notes.delete(study, "p1", dropped.noteId))
        assertEquals(false, notes.participantExists(study, "nobody"))
        // A note must have text.
        assertThrows(java.sql.SQLException::class.java) {
            savepoint(sql.connection) { notes.create(study, "p1", StudyTeamNoteRequest(" ", LocalDate.parse("2026-03-04")), "r") }
        }
        // The single free-text field is gone.
        assertEquals(0L, count(sql, "SELECT count(*) FROM information_schema.columns " +
            "WHERE table_name = 'study_participants' AND column_name = 'participant_notes'"))
        val exports = ServerMadeExports(resolver)
        val scope = ServerMadeExports.Scope(study, setOf("p1", "p2"), enrolledAt.minusDays(1), enrolledAt.plusDays(10), ZoneId.of(zone))
        val dates = exports.studyDates(scope).toList()
        assertEquals("p1", dates.first()["participant_id"])
        assertEquals(LocalDate.parse("2026-03-02").toString(), dates.first()["start_date"].toString())
        val devices = exports.enrolledDevices(scope, typed = false).single()
        assertEquals(listOf("p1", "1"), listOf(devices["participant_id"], devices["device_count"].toString()))
        val sharing = exports.deviceSharing(scope, typed = false).single()
        assertEquals(listOf("p1", "Shared"), listOf(sharing["participant_id"], sharing["sharing_status"]))
        // The download covers the notes whose day falls in the period.
        val noted = exports.studyTeamNotes(scope, typed = false).single()
        assertEquals(listOf("Called twice; phone was off", "2026-03-04", "researcher-2"),
            listOf(noted["note"], noted["refers_to"].toString(), noted["edited_by"]))
        val later = scope.copy(start = enrolledAt.plusDays(15), end = enrolledAt.plusDays(30))
        assertEquals(listOf(visit.noteId.toString()), exports.studyTeamNotes(later, typed = false).map { it["note_id"] })
        val availability = exports.serverAvailability(scope, typed = false).toList()
        assertTrue(availability.toString(), availability.any { it.values.contains("Down") })
        // Status changes and model changes are recorded when they happen (today); the answers carry their own times.
        val today = scope.copy(start = OffsetDateTime.now().minusDays(1), end = OffsetDateTime.now().plusDays(1))
        val history = exports.participantHistory(scope, typed = false).toList() +
            exports.participantHistory(today, typed = false).toList()
        val kinds = history.map { it["event_kind"] }.toSet()
        assertTrue(kinds.toString(), kinds.containsAll(setOf("PARTICIPATION_STATUS", "SHARED_DEVICE", "SILENCE_FORM", "DEVICE_MODEL")))
        // The combined file and the Original Chronicle file read every separated table.
        exports.combinedUsage(scope, typed = false).toList()
        exports.combinedUsage(scope, typed = true).toList()
        exports.originalChronicleUsage(scope, inAppSectionsOn = true).toList()
    }

    private fun historyValues(sql: Statement, participant: String, kind: String): List<String> =
        sql.queryFixture("""
            SELECT coalesce(value_before, '') || '|' || value_after FROM participant_history
            WHERE study_id = ? AND participant_id = ? AND event_kind = ?
            ORDER BY occurred_at, recorded_at, history_id
        """, study, participant, kind) { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }

    private fun count(sql: Statement, query: String, vararg parameters: Any): Long =
        sql.queryFixture(query, *parameters) { rows -> check(rows.next()); rows.getLong(1) }

    private fun string(sql: Statement, query: String, vararg parameters: Any): String? =
        sql.queryFixture(query, *parameters) { rows -> check(rows.next()); rows.getString(1) }

    private fun savepoint(connection: Connection, block: () -> Unit) {
        val point = connection.setSavepoint()
        try {
            block()
        } finally {
            connection.rollback(point)
        }
    }
}
