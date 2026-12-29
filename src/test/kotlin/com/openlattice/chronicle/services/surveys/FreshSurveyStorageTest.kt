package com.openlattice.chronicle.services.surveys

import com.geekbeast.configuration.postgres.PostgresFlavor
import com.geekbeast.mappers.mappers.ObjectMappers
import com.geekbeast.rhizome.KotlinDelegatedStringSet
import com.hazelcast.core.HazelcastInstance
import com.hazelcast.map.IMap
import com.openlattice.chronicle.android.ChronicleUsageEvent
import com.openlattice.chronicle.android.usageInteractionType
import com.openlattice.chronicle.collection.AndroidSystemEvent
import com.openlattice.chronicle.collection.AndroidCollectionSection
import com.openlattice.chronicle.collection.CollectionSettings
import com.openlattice.chronicle.collection.IosCollectionSection
import com.openlattice.chronicle.collection.IosCollectionSource
import com.openlattice.chronicle.collection.IosSourceSetting
import com.openlattice.chronicle.settings.AppUsageFrequency
import com.openlattice.chronicle.storage.ParticipantHistoryRepository
import com.openlattice.chronicle.study.AppUsageSurveySetting
import com.openlattice.chronicle.study.StudyFeature
import com.openlattice.chronicle.study.StudySettingType
import com.openlattice.chronicle.study.StudySettings
import com.openlattice.chronicle.survey.AppUsageAnswer
import com.openlattice.chronicle.survey.AppUsageDayState
import com.openlattice.chronicle.controllers.TestSecurityUtils
import com.openlattice.chronicle.mapstores.apps.FilteredAppsMapstore
import com.openlattice.chronicle.participants.ParticipantStats
import com.openlattice.chronicle.services.ScheduledTasksManager
import com.openlattice.chronicle.services.studies.CollectionUploadRequest
import com.openlattice.chronicle.services.studies.StudyManager
import com.openlattice.chronicle.services.timeusediary.TimeUseDiaryService
import com.openlattice.chronicle.services.upload.StorageIngest
import com.openlattice.chronicle.services.upload.androidSystemEvent
import com.openlattice.chronicle.services.upload.usageEvents
import com.openlattice.chronicle.storage.ResolvedStorage
import com.openlattice.chronicle.storage.StorageResolver
import com.openlattice.chronicle.storage.tasks.RecalculateParticipantStatsTask
import com.openlattice.chronicle.survey.Question
import com.openlattice.chronicle.survey.Questionnaire
import com.openlattice.chronicle.survey.QuestionnaireUpdate
import com.openlattice.chronicle.timeusediary.TimeUseDiaryDownloadDataType
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.Test
import org.mockito.Mockito
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.sql.Statement
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.UUID

/** run-fresh.sh with a JUnit runner. Exercise the actual PG19 roles, controls and projection views. */
class FreshSurveyStorageTest {
    private val study = UUID.randomUUID()
    private val firstPhone = UUID.randomUUID()
    private val iphone = UUID.randomUUID()
    private val iphoneKey = UUID.randomUUID()
    private val secondPhone = UUID.randomUUID()
    private val diary = UUID.randomUUID()
    private val candidate = UUID.randomUUID()
    private val start = OffsetDateTime.parse("2026-04-03T01:00:00Z")
    private val end = start.plusHours(1)
    private val zone = ZoneId.of("America/Santiago")

    private fun freshConfig(): HikariConfig {
        val port = System.getenv("STORAGE_FRESH_PORT")
        assumeNotNull(port)
        return HikariConfig().apply {
            jdbcUrl = "jdbc:postgresql://127.0.0.1:${port.toInt()}/chronicle_fresh"
            username = "fresh_owner"
            password = System.getenv("POSTGRES_PASSWORD")
            maximumPoolSize = 3
        }
    }

    @Test fun oneFailedStudyDoesNotSkipLaterStudiesOrTheOtherPlatform() {
        val other = FreshSurveyStorageTest()
        HikariDataSource(freshConfig()).use { pool ->
            pool.connection.use { db ->
                db.createStatement().use { sql ->
                    seedSurveyStudy(sql)
                    other.seedSurveyStudy(sql)
                }
            }
            val studies = listOf(study, other.study)
            val expected = studies.flatMap { id ->
                listOf(
                    ParticipantStats(id, "p", iosUniqueDates = setOf(end.toLocalDate())),
                    ParticipantStats(id, "p", androidUniqueDates = setOf(start.atZoneSameInstant(zone).toLocalDate())),
                )
            }
            val task = RecalculateParticipantStatsTask()
            for (failed in expected.filter { it.studyId == study }) {
                val manager = mock<StudyManager>()
                val failure = IllegalStateException("study unavailable")
                Mockito.doThrow(failure).doNothing().`when`(manager).insertOrUpdateParticipantStats(failed)
                assertSame(failure, assertThrows(IllegalStateException::class.java) {
                    task.recalculateParticipantStats(manager, studies, pool)
                })
                expected.forEach { verify(manager).insertOrUpdateParticipantStats(it) }

                task.recalculateParticipantStats(manager, studies, pool)
                expected.forEach { verify(manager, Mockito.times(2)).insertOrUpdateParticipantStats(it) }
            }
        }
    }

    @Test fun surveyAndDiaryBindings() {
        val config = freshConfig()
        HikariDataSource(config).use { pool -> pool.connection.use { db -> db.createStatement().use(::seedSurveyStudy) } }
        config.connectionInitSql = "SET ROLE chronicle_app; SET app.is_admin = 'false'; SET app.authorized_studies = '$study'"
        HikariDataSource(config).use { pool ->
            val storage = mock<StorageResolver>()
            whenever(storage.getPlatformStorage()).thenReturn(pool)
            whenever(storage.getPlatformReadStorage()).thenReturn(pool)
            whenever(storage.resolveAndGetFlavor(study)).thenReturn(ResolvedStorage(PostgresFlavor.VANILLA, pool))
            val questionnaire = UUID.randomUUID()
            val day = start.atZoneSameInstant(zone).toLocalDate()
            checkQuestionnaireAndAnswers(pool, storage, questionnaire, day)
            val cache = mutableMapOf<UUID, KotlinDelegatedStringSet>()
            val surveys = surveysWithFilterCache(pool, storage, cache)
            assertTrue(surveys.getQuestionnaire(study, questionnaire).active)
            TestSecurityUtils.setupSecurityContext()
            try {
                checkFilteredApps(surveys, questionnaire, cache)
            } finally { TestSecurityUtils.clearSecurityContext() }
            assertFalse(surveys.getStudyQuestionnaires(study).single().active)
            // One Android minute plus the revised iOS total of 22 seconds for the same window.
            assertEquals(82.0, surveys.getDeviceUsageData(study, "p", start, end).totalTime, 0.0)
            checkStatsAndDiaries(pool, storage, day)
            checkSeparatedRestarts(pool, storage)
            checkIphoneSurvey(pool, storage, day)
        }
    }

    private fun checkIphoneSurvey(pool: HikariDataSource, storage: StorageResolver, day: LocalDate) {
        val survey = surveysWithFilterCache(pool, storage, mutableMapOf(), end.plusDays(1).toInstant())
        val rules = AppUsageDayRules(zone, 22, AppUsageFrequency.HOURLY, iphone, iphoneKey)
        fun share(value: Boolean) = pool.connection.use {
            ParticipantHistoryRepository(it).recordSharedDevice(study, "p", iphone, null, value, OffsetDateTime.now())
        }
        fun detail() = survey.getAppUsageDay(study, "p", day, rules)
        assertEquals(null, survey.getAppUsageDays(study, "p", rules))
        share(true)
        val listed = checkNotNull(survey.getAppUsageDays(study, "p", rules)).days.single()
        assertEquals(day, listed.date)
        assertEquals(0, listed.screenTimeCoverage?.completeHours)
        val app = detail().apps.single()
        assertEquals("ios.app", app.appPackageName)
        assertEquals(start.toInstant(), app.blocks.single().start.toInstant())
        assertTrue(survey.getAppUsageDay(study, "p", day, rules.copy(thresholdSeconds = 23)).apps.isEmpty())
        survey.submitAppUsageDay(study, "p", day, listOf(AppUsageAnswer("ios.app", start, listOf("Child"))), rules)
        assertEquals(AppUsageDayState.ANSWERED, detail().state)
        share(false)
        assertEquals(null, survey.getAppUsageDays(study, "p", rules))
    }

    private fun checkSeparatedRestarts(pool: HikariDataSource, storage: StorageResolver) {
        val midnight = start.plusDays(1).toLocalDate().atStartOfDay(zone).toOffsetDateTime()
        fun usage(app: String, minute: Long, kind: Int) = ChronicleUsageEvent(
            app, usageInteractionType(kind), kind, midnight.plusMinutes(minute), zone.id, app,
            clientEventId = UUID.randomUUID(), usageIdentityVersion = 2, uncertainReread = false,
        )
        fun system(minute: Long, kind: Int) = AndroidSystemEvent(
            UUID.randomUUID(), kind, usageInteractionType(kind), "android", midnight.plusMinutes(minute), zone.id,
            usageIdentityVersion = 2, uncertainReread = false,
        )
        pool.connection.use { db ->
            db.autoCommit = false
            fun writer(device: UUID) = StorageIngest(db, CollectionUploadRequest(study, "p", device, null, null), 300, 200)
            val first = listOf(usage("closed", -3, 1), usage("closed", 8, 2), usage("same", -1, 1),
                usage("lost", 3, 1), usage("lost", 9, 2), usage("original", 6, 1), usage("android", 7, 26))
            writer(firstPhone).usageEvents(first, first.size)
            writer(firstPhone).androidSystemEvent(listOf(system(-2, 26), system(2, 26), system(5, 27)))
            writer(secondPhone).usageEvents(listOf(usage("same", -4, 1), usage("same", 10, 2)), 2)
            db.commit()
        }
        val store = AppUsageSurveyStore(storage)
        fun at(minute: Long) = midnight.plusMinutes(minute).toInstant()
        fun intervals(from: Long, to: Long): Map<String, List<OpenEndRange<Instant>>> {
            val span = at(from)..<at(to)
            return AppUsageDays.foreground(store.transitions(study, "p", span, setOf("android")), span)
        }
        val day = intervals(0, 11)
        assertFalse("shutdown before midnight", day.containsKey("closed"))
        assertFalse("startup without shutdown drops an unbounded session", day.containsKey("lost"))
        assertEquals(listOf(at(6)..<at(7)), day["original"])
        assertEquals(listOf(at(0)..<at(2), at(0)..<at(10)), day.getValue("same").sortedBy { it.endExclusive })
        assertFalse("startup beyond the requested end", intervals(3, 4).containsKey("lost"))
    }

    private fun seedSurveyStudy(sql: Statement) {
        val screenTime = IosCollectionSource.SCREEN_TIME
        val settings = ObjectMappers.getJsonMapper().writeValueAsString(StudySettings(mapOf(
            StudySettingType.AppUsageSurvey to AppUsageSurveySetting(iosEnabled = true),
            StudySettingType.DataCollection to CollectionSettings(AndroidCollectionSection(),
                IosCollectionSection(mapOf(screenTime to IosSourceSetting(enabled = true))), settingsVersion = 1),
        )))
        sql.execute("""
            INSERT INTO studies (study_id, title, modules, settings)
            VALUES ('$study', 'Survey fixture', '{"${StudyFeature.CHRONICLE_DATA_COLLECTION.name}":{}}', '$settings');
            INSERT INTO candidates (candidate_id) VALUES ('$candidate');
            INSERT INTO study_participants (study_id, participant_id, candidate_id, participation_status)
                VALUES ('$study', 'p', '$candidate', 'ENROLLED');
            INSERT INTO time_use_diary_submissions VALUES
                ('$diary', '$study', 'p', '$start', '[]'), (gen_random_uuid(), '$study', 'p', '$end', '[]');
        """)
        seedUsage(sql, study, start, end)
        sql.execute("""
            INSERT INTO api_keys(key_id, study_id, key_hash, key_prefix, scope, created_by, created_at, expires_at, participant_id,
                random_device_id) VALUES ('$iphoneKey','$study','$iphoneKey','test','WRITE','test','$start',now()+interval '1 day','p','$iphone');
            INSERT INTO participant_collection_acknowledgment(id, study_id, participant_id, source_random_device_id,
                acknowledged_modules, acknowledged_at, settings_version, evidence_access_code_id, evidence_api_key_id,
                platform, build, decision_seq, receipt_provenance)
            VALUES (gen_random_uuid(),'$study','p','$iphone','["${screenTime.id}"]','$start',1,gen_random_uuid(),
                '$iphoneKey','ios','app_store',1,1);
            INSERT INTO devices(study_id, participant_id, random_device_id, device_type, source_device)
            VALUES ('$study','p','$secondPhone','Android','{}')
        """)
    }

    private fun checkQuestionnaireAndAnswers(pool: HikariDataSource, storage: StorageResolver, questionnaire: UUID, day: LocalDate) {
        pool.connection.use { db ->
            val repo = QuestionnaireRepository(db)
            repo.insert(study, questionnaire, Questionnaire(null, "Mood", null,
                questions = listOf(Question("How are you?")), recurrenceRule = null))
            val snapshot = ObjectMappers.getJsonMapper().readTree(repo.loadSnapshot(study, questionnaire))
            assertTrue(snapshot.required("active").booleanValue())
            val store = AppUsageSurveyStore(storage)
            val names = listOf("Guest", "  Élise  ")
            val row = AppUsageAnswerRow(ListedApp("app", "Label", emptyList()), start.toInstant(), names)
            assertTrue(store.insert(db, study, "p", day, zone, end, listOf(row)))
            assertFalse(store.insert(db, study, "p", day, zone, end, listOf(row)))
            assertEquals(StoredAnswer("app", start.toInstant(), day, zone, names), store.answers(db, study, "p").single())
        }
    }

    private fun surveysWithFilterCache(
        pool: HikariDataSource,
        storage: StorageResolver,
        cache: MutableMap<UUID, KotlinDelegatedStringSet>,
        now: Instant = end.toInstant(),
    ): SurveysService {
        val hazelcast = mock<HazelcastInstance>()
        val excluded = mock<IMap<UUID, KotlinDelegatedStringSet>>()
        val defaults = mock<ScheduledTasksManager>()
        whenever(defaults.systemAppPackageNames).thenReturn(setOf("app"))
        whenever(excluded[study]).thenAnswer { cache[study] }
        Mockito.doAnswer {
            cache.putAll(FilteredAppsMapstore(pool).loadAll(setOf(study)))
            null
        }.`when`(excluded).loadAll(setOf(study), true)
        whenever(hazelcast.getMap<UUID, KotlinDelegatedStringSet>("FILTERED_APPS")).thenReturn(excluded)
        return SurveysService(hazelcast, storage, mock(), defaults, mock(), mock(), Clock.fixed(now, zone))
    }

    private fun checkFilteredApps(surveys: SurveysService, questionnaire: UUID, cache: Map<UUID, KotlinDelegatedStringSet>) {
        surveys.updateQuestionnaire(study, questionnaire, QuestionnaireUpdate("Mood", null, active = false, questions = null))
        val revision = surveys.getFilteredAppsSnapshot(study).revision
        val filtered = surveys.setAppsFilteredForStudyAppUsageSurvey(study, setOf("app"), revision)
        assertEquals(setOf("app"), cache.getValue(study).toSet())
        assertEquals(22.0, surveys.getDeviceUsageData(study, "p", start, end).totalTime, 0.0)
        val cleared = surveys.setAppsFilteredForStudyAppUsageSurvey(study, emptySet(), filtered)
        assertEquals(FilteredAppsSnapshot(emptyList(), cleared), surveys.getFilteredAppsSnapshot(study))
        assertTrue(cache.getValue(study).isEmpty())
    }

    private fun checkStatsAndDiaries(pool: HikariDataSource, storage: StorageResolver, day: LocalDate) {
        // The Android events fall on the previous day in Santiago. Screen Time uses UTC.
        val manager = mock<StudyManager>()
        RecalculateParticipantStatsTask().recalculateParticipantStats(manager, listOf(study), pool)
        verify(manager).insertOrUpdateParticipantStats(ParticipantStats(study, "p", androidUniqueDates = setOf(day)))
        verify(manager).insertOrUpdateParticipantStats(ParticipantStats(study, "p", iosUniqueDates = setOf(end.toLocalDate())))
        val diaries = TimeUseDiaryService(storage, mock(), mock())
        assertEquals(mapOf(start to setOf(diary)), diaries.getParticipantTUDSubmissionsByDate(study, "p", start, end))
        assertEquals(mapOf(day to setOf(diary)), diaries.getStudyTUDSubmissionIdsByDate(study, start, end, zone))
        assertTrue(diaries.getStudyTUDSubmissions(study, setOf("p"), TimeUseDiaryDownloadDataType.DayTime,
            start, end).flatten().isEmpty())
    }

    private fun seedUsage(sql: Statement, study: UUID, start: OffsetDateTime, end: OffsetDateTime) {
        fun id(time: OffsetDateTime) = UUID((time.toInstant().toEpochMilli() shl 16) or 0x7000L, Long.MIN_VALUE)
        sql.execute("""
            INSERT INTO devices(study_id, participant_id, random_device_id, device_type, source_device)
            VALUES ('$study','p','$firstPhone','Android','{}'), ('$study','p','$iphone','Ios','{}');
            INSERT INTO streams (study_id, study_key, participant_id, device_id, source_id)
            SELECT study_id, study_key, participant_id, device_id, source_id
            FROM studies JOIN devices USING (study_id) JOIN sources
                ON name = CASE device_type WHEN 'Android' THEN 'android_usage_events' ELSE 'ios_screen_time' END
            WHERE study_id = '$study';
            INSERT INTO builds (platform,distribution,version,build_number)
            VALUES ('android','$study','test','1'), ('ios','$study','test','1');
            INSERT INTO time_zones (name) VALUES ('Etc/UTC') ON CONFLICT DO NOTHING;
            INSERT INTO uploads(received_at,device_id,records_sent,records_stored,records_duplicate,
                records_rejected,body_bytes,wire_bytes,family,outcome)
            SELECT now(),device_id,2,2,0,0,300,200,CASE WHEN device_type='Android' THEN 23 ELSE 3 END,1
            FROM devices WHERE study_id = '$study';
            INSERT INTO android_usage_events
            SELECT observed,upload_id,rid,stream_id,observed,-10800,-10800,kind,build_id,0,0,1,2,NULL,false,
                   'app',NULL,'Android','America/Santiago',''
            FROM streams JOIN uploads USING(device_id) JOIN builds ON platform='android' AND distribution='$study'
            CROSS JOIN (VALUES ('$start'::timestamptz,'${id(start)}'::uuid,1),
                ('${start.plusMinutes(1)}'::timestamptz,'${id(start.plusMinutes(1))}'::uuid,2)) e(observed,rid,kind)
            WHERE study_id='$study' AND family=23;
            INSERT INTO screen_time_items(stream_id,row_kind,app_name,bundle_identifier)
            SELECT stream_id,1,'Music','ios.app' FROM streams JOIN sources USING(source_id)
            WHERE study_id='$study' AND name='ios_screen_time';
            INSERT INTO ios_screen_time_captures(recorded_at,upload_id,record_id,stream_id,
                observation_start_at,observation_end_at,zone_id,offset_seconds,build_id,screen_time_item_id,
                observation_start_offset_seconds,observation_end_offset_seconds,duration_seconds,recorded_ns,
                observation_start_ns,observation_end_ns,screen_time_updated_at,screen_time_updated_ns,screen_time_updated_offset_seconds)
            SELECT observed,upload_id,rid,stream_id,'$start','$end',zone_id,0,build_id,screen_time_item_id,0,0,seconds,0,0,0,observed,0,0
            FROM screen_time_items JOIN streams USING(stream_id) JOIN uploads USING(device_id)
            JOIN builds ON platform='ios' AND distribution='$study' JOIN time_zones ON name='Etc/UTC'
            CROSS JOIN (VALUES ('$end'::timestamptz,'${id(end)}'::uuid,10),
                ('${end.plusMinutes(1)}'::timestamptz,'${id(end.plusMinutes(1))}'::uuid,22)) e(observed,rid,seconds)
            WHERE study_id='$study' AND family=3;
        """)
    }
}
