package com.openlattice.chronicle.services.surveys

import com.openlattice.chronicle.testing.executeFixture
import com.geekbeast.configuration.postgres.PostgresFlavor
import com.geekbeast.mappers.mappers.ObjectMappers
import com.geekbeast.rhizome.KotlinDelegatedStringSet
import com.hazelcast.core.HazelcastInstance
import com.hazelcast.map.IMap
import com.openlattice.chronicle.android.ChronicleUsageEvent
import com.openlattice.chronicle.collection.AndroidCollectionSection
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.AndroidSourceSetting
import com.openlattice.chronicle.collection.CollectionSettings
import com.openlattice.chronicle.collection.IosCollectionSection
import com.openlattice.chronicle.participantaccess.ParticipantFormKind
import com.openlattice.chronicle.services.participantaccess.ParticipantFormAccessScope
import com.openlattice.chronicle.services.participantaccess.ParticipantFormSubmissionReceiptService
import com.openlattice.chronicle.services.participantaccess.SubmissionReceiptScope
import com.openlattice.chronicle.services.studies.CollectionUploadRequest
import com.openlattice.chronicle.services.upload.StorageIngest
import com.openlattice.chronicle.services.upload.usageEvents
import com.openlattice.chronicle.settings.AppUsageFrequency
import com.openlattice.chronicle.storage.ResolvedStorage
import com.openlattice.chronicle.storage.StorageResolver
import com.openlattice.chronicle.storage.withTransaction
import com.openlattice.chronicle.study.StudyFeature
import com.openlattice.chronicle.study.StudySettingType
import com.openlattice.chronicle.study.StudySettings
import com.openlattice.chronicle.survey.AppUsageAnswer
import com.openlattice.chronicle.survey.AppUsageDayConflict
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.sql.Connection
import java.time.Clock
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.UUID

/** SRV-EXP-30 on run-fresh.sh. Each call owns its transaction so a retry observes a committed receipt. */
class FreshSurveyRetryTest {
    private val study = UUID.randomUUID()
    private val phone = UUID.randomUUID()
    private val code = UUID.randomUUID()
    private val start = OffsetDateTime.parse("2026-01-01T00:00:00Z")
    private val zone = ZoneId.of("Etc/UTC")
    private val date = start.toLocalDate()
    private val mapper = ObjectMappers.newJsonMapper()

    @Test fun committedAppUsageRetryReplaysOnlyTheOriginalKey() {
        val port = System.getenv("STORAGE_FRESH_PORT")
        assumeNotNull(port)
        val config = HikariConfig().apply {
            jdbcUrl = "jdbc:postgresql://127.0.0.1:${port.toInt()}/chronicle_fresh"
            username = "fresh_owner"
            password = System.getenv("POSTGRES_PASSWORD")
            maximumPoolSize = 2
        }
        HikariDataSource(config).use { pool -> pool.connection.use { db -> db.withTransaction { seed(db); db.commit() } } }
        config.connectionInitSql = "SET ROLE chronicle_app; SET app.is_admin = 'false'; SET app.authorized_studies = '$study'"
        HikariDataSource(config).use { pool ->
            val storage = mock<StorageResolver>()
            whenever(storage.getPlatformStorage()).thenReturn(pool)
            whenever(storage.resolveAndGetFlavor(study)).thenReturn(ResolvedStorage(PostgresFlavor.VANILLA, pool))
            val hazelcast = mock<HazelcastInstance>()
            val excluded = mock<IMap<UUID, KotlinDelegatedStringSet>>()
            whenever(excluded[study]).thenReturn(KotlinDelegatedStringSet(emptySet()))
            whenever(hazelcast.getMap<UUID, KotlinDelegatedStringSet>("FILTERED_APPS")).thenReturn(excluded)
            val clock = Clock.fixed(start.plusDays(1).plusHours(1).toInstant(), zone)
            val surveys = SurveysService(hazelcast, storage, mock(), mock(), mock(), mock(), clock)
            val receipts = ParticipantFormSubmissionReceiptService(storage, mapper)
            val rules = AppUsageDayRules(zone, 60, AppUsageFrequency.DAILY)
            val kind = ParticipantFormKind.APP_USAGE
            val scope = ParticipantFormAccessScope(code, study, "p", kind, null, null, OffsetDateTime.now().plusDays(1))
            val answers = listOf(AppUsageAnswer("org.example", start, listOf("Child")))
            // SurveyController gives each new attempt its own resource key so a day can gain new apps.
            fun submit(key: UUID) = receipts.executeWithoutResult(
                SubmissionReceiptScope(scope, kind, "app-usage:$date:$key", key), answers,
            ) { db -> surveys.submitAppUsageDay(db, study, "p", date, answers, rules) }

            val key = UUID.randomUUID()
            fun checkCommitted() = checkCommittedOnce(pool, storage, key)

            assertFalse(submit(key).replayed)
            checkCommitted()
            assertTrue(submit(key).replayed)
            checkCommitted()
            val conflict = assertThrows(AppUsageDayConflictException::class.java) { submit(UUID.randomUUID()) }
            assertEquals(409, conflict.statusCode.value())
            assertEquals(AppUsageDayConflict.ALREADY_ANSWERED, conflict.conflict)
            checkCommitted()
        }
    }

    private fun checkCommittedOnce(pool: HikariDataSource, storage: StorageResolver, key: UUID) = pool.connection.use { db ->
        val expected = StoredAnswer("org.example", start.toInstant(), date, zone, listOf("Child"))
        assertEquals(listOf(expected), AppUsageSurveyStore(storage).answers(db, study, "p"))
        db.createStatement().use { sql ->
            sql.executeQuery("""
                SELECT idempotency_key, status FROM participant_form_submission_receipts WHERE study_id = '$study'
            """).use { rows ->
                assertTrue(rows.next())
                assertEquals(key, rows.getObject(1, UUID::class.java))
                assertEquals("COMPLETED", rows.getString(2))
                assertFalse(rows.next())
            }
        }
    }

    private fun seed(db: Connection) {
        val settings = CollectionSettings(
            android = AndroidCollectionSection(mapOf(AndroidCollectionSource.USER_IDENTIFICATION to AndroidSourceSetting(enabled = true))),
            ios = IosCollectionSection(), settingsVersion = 2,
        )
        db.prepareStatement("""
            INSERT INTO studies (study_id, title, settings, modules)
            VALUES ('$study', 'Survey retry', ?::jsonb, jsonb_build_object('${StudyFeature.CHRONICLE_DATA_COLLECTION.name}', '{}'::jsonb))
        """).use { sql ->
            sql.setString(1, mapper.writeValueAsString(StudySettings(mapOf(StudySettingType.DataCollection to settings))))
            sql.executeUpdate()
        }
        db.createStatement().use { sql ->
            sql.executeFixture("""
                WITH candidate AS (INSERT INTO candidates (candidate_id) VALUES (gen_random_uuid()) RETURNING candidate_id)
                INSERT INTO study_participants (study_id, participant_id, candidate_id, participation_status)
                SELECT ?, 'p', candidate_id, 'ENROLLED' FROM candidate;
                INSERT INTO devices (study_id, participant_id, random_device_id, device_type, source_device)
                VALUES (?, 'p', ?, 'Android', '{}');
                INSERT INTO api_keys (key_id, study_id, key_hash, key_prefix, scope, created_by, created_at, expires_at,
                    participant_id, random_device_id)
                VALUES (gen_random_uuid(), ?, gen_random_uuid()::text, 'test', 'WRITE', 'fixture', ?,
                    now() + interval '1 day', 'p', ?);
                INSERT INTO participant_form_access_codes (access_code_id, token_hash, study_id, participant_id,
                    form_kind, issuer_type, issued_by, exchanged_at, expires_at)
                VALUES (?, sha256(uuid_send(?::uuid)), ?, 'p', 'APP_USAGE', 'RESEARCHER',
                    'fixture', now(), now() + interval '1 day');
                SELECT set_config('app.authorized_studies', ?, true);
                SET LOCAL app.is_admin = 'false';
                SET LOCAL ROLE chronicle_app;
            """, study, study, phone, study, start, phone, code, code, study, study)
        }
        fun event(minutes: Long, kind: String, type: Int) = ChronicleUsageEvent(
            "org.example", kind, type, start.plusMinutes(minutes), zone.id, "Example", null, null, UUID.randomUUID(), 2, false,
        )
        val events = listOf(event(1, "Activity Resumed", 1), event(4, "Activity Paused", 2))
        StorageIngest(db, CollectionUploadRequest(study, "p", phone, null, null), 300, 200).usageEvents(events, events.size)
    }
}
