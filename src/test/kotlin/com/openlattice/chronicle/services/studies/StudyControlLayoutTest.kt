package com.openlattice.chronicle.services.studies

import com.hazelcast.core.HazelcastInstance
import com.hazelcast.map.IMap
import com.openlattice.chronicle.controllers.TestSecurityUtils
import com.openlattice.chronicle.hazelcast.HazelcastMap
import com.openlattice.chronicle.ids.HazelcastIdGenerationService
import com.openlattice.chronicle.mapstores.storage.StudyLimitsMapstore
import com.openlattice.chronicle.mapstores.storage.StudyMapstore
import com.openlattice.chronicle.services.delete.DataDeletionOrchestrator
import com.openlattice.chronicle.services.enrollment.loadLockedStudy
import com.openlattice.chronicle.services.webhooks.WebhookPayload
import com.openlattice.chronicle.services.webhooks.WebhookService
import com.openlattice.chronicle.storage.PinnedPlatformConnection
import com.openlattice.chronicle.storage.StorageLayout
import com.openlattice.chronicle.storage.StorageResolver
import com.openlattice.chronicle.study.Study
import com.openlattice.chronicle.study.StudyLifecycleStatus
import com.openlattice.chronicle.study.StudyLimits
import com.openlattice.chronicle.study.StudyUpdate
import com.openlattice.chronicle.webhooks.WebhookEventType
import com.zaxxer.hikari.HikariDataSource
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assume.assumeNotNull
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.Statement
import java.time.OffsetDateTime
import java.util.UUID

class StudyControlLayoutTest {
    @After
    fun clear() = TestSecurityUtils.clearSecurityContext()

    /** Empty disposable PG19 database only. No webhook dispatcher runs. */
    @Test
    fun studyCoordinatesLimitsAndWebhookLabelsSurviveCutover() {
        val port = System.getenv("STORAGE_STUDY_TEST_PORT")
        assumeNotNull(port)
        TestSecurityUtils.setupSecurityContext()
        HikariDataSource().use { pool ->
            pool.jdbcUrl = "jdbc:postgresql://127.0.0.1:${port.toInt()}/chronicle_study_test"
            pool.username = "testuser"
            pool.password = System.getenv("POSTGRES_PASSWORD")
            val resolver = mock<StorageResolver>()
            whenever(resolver.getPlatformStorage()).thenReturn(pool)
            pool.connection.use { db ->
                check(db.metaData.databaseMajorVersion == 19)
                db.createStatement().use { sql -> cutOver(sql, pool, resolver) }
            }
        }
    }

    private fun cutOver(sql: Statement, pool: HikariDataSource, resolver: StorageResolver) {
        sql.execute("""
            CREATE TABLE chronicle_usage_events(id bigint);
            CREATE TABLE studies(study_id uuid PRIMARY KEY, title text, description text,
                lat float8, lon float8, study_group text, study_version text, contact text, storage text,
                settings jsonb, modules jsonb, study_phone_number text, settings_revision bigint DEFAULT 0,
                created_at timestamptz DEFAULT now(), updated_at timestamptz DEFAULT now(),
                started_at timestamptz DEFAULT now(), ended_at timestamptz DEFAULT 'infinity',
                lifecycle_status text DEFAULT 'ACTIVE', collection_closed_at timestamptz);
            CREATE TABLE study_lifecycle_events(event_id uuid, study_id uuid, previous_status text,
                new_status text, changed_by text, reason text);
            CREATE TABLE study_deletion_schedule(study_id uuid PRIMARY KEY, scheduled_by text,
                delete_after timestamptz, operation_id uuid, previous_status text, created_at timestamptz);
            CREATE TABLE organization_studies(study_id uuid, organization_id uuid, user_id text, settings jsonb);
            CREATE TABLE permissions(acl_key uuid[], principal_id text, permissions text[]);
            CREATE TABLE data_deletion_operations(study_id uuid, mode text, status text);
            CREATE FUNCTION chronicle_participant_data_visible(uuid, text) RETURNS boolean
                LANGUAGE SQL AS 'SELECT true';
            CREATE TABLE study_limits(study_id uuid PRIMARY KEY, study_duration jsonb,
                data_retention jsonb, study_ends timestamptz, data_expires timestamptz, participant_limit integer);
            CREATE TABLE webhook_registrations(webhook_id uuid PRIMARY KEY, study_id uuid, url text,
                event_types text[], enabled boolean, description text, created_at timestamptz DEFAULT now());
            CREATE TABLE webhook_deliveries(delivery_id uuid, webhook_id uuid, event_type text,
                payload jsonb, delivery_state text, participant_id text, status int DEFAULT 202,
                attempt_count int DEFAULT 0, created_at timestamptz DEFAULT now(), last_attempt_at timestamptz,
                outcome_code text, available_at timestamptz DEFAULT now(), completed_at timestamptz)
        """)
        // PG19 must reject legacy names until the storage transition is complete.
        val incomplete = assertThrows(IllegalStateException::class.java) { StorageLayout.isModern(sql.connection) }
        assertEquals("Incomplete Chronicle storage layout", incomplete.message)
        sql.execute("""
            ALTER TABLE chronicle_usage_events RENAME TO legacy_usage;
            CREATE TABLE streams(id bigint);
            CREATE TABLE chronicle_storage_history(baseline text);
            INSERT INTO chronicle_storage_history VALUES ('pg19-1')
        """)
        val controlTables = setOf(
            "public.study_deletion_schedule", "public.study_deletion_schedules",
            "public.studies", "public.study_limits", "public.webhook_registrations", "public.webhook_deliveries",
        )
        Files.readAllLines(Path.of("src/main/resources/db/storage-transition/controls.sql"))
            .filter { it.startsWith("ALTER TABLE public.") && it.split(" ")[2] in controlTables }
            .forEach { sql.execute(it) }
        exercise(pool, resolver)
    }

    private class ControlServices(
        val resolver: StorageResolver,
        val limits: StudyLimitsService,
        val webhooks: WebhookService,
        val service: StudyService,
    )

    private fun exercise(pool: HikariDataSource, resolver: StorageResolver) {
        val hazelcast = mock<HazelcastInstance>()
        val cache = mock<IMap<UUID, StudyLimits>>()
        val studies = mock<IMap<UUID, Study>>()
        whenever(hazelcast.getMap<UUID, StudyLimits>(HazelcastMap.STUDY_LIMITS.name)).thenReturn(cache)
        whenever(hazelcast.getMap<UUID, Study>(HazelcastMap.STUDIES.name)).thenReturn(studies)
        val limits = StudyLimitsService(resolver, hazelcast)
        val webhooks = WebhookService(resolver, mock(), mock())
        val service = StudyService(
            resolver, mock(), mock(), mock(), mock(), mock(), limits, mock(), hazelcast, mock(), webhooks,
        )
        val services = ControlServices(resolver, limits, webhooks, service)
        val study = UUID.randomUUID()
        val organization = UUID.randomUUID()
        val hook = UUID.randomUUID()
        pool.connection.use { db ->
            checkCoordinates(pool, db, services, study, organization, hook)
            checkLimits(pool, db, services, study)
            checkWebhooksAndLifecycle(db, services, study, hook)
        }
    }

    private fun checkCoordinates(
        pool: HikariDataSource,
        db: Connection,
        services: ControlServices,
        study: UUID,
        organization: UUID,
        hook: UUID,
    ) {
        val service = services.service
        db.autoCommit = false
        PinnedPlatformConnection.committing(pool, db) {
            service.createStudy(db, Study(
                study, "Test", contact = "test@example.invalid", lat = 18.0, organizationIds = setOf(organization),
            ))
        }
        db.autoCommit = true
        assertEquals(18.0, loadLockedStudy(db, study).lat, 0.0)
        db.createStatement().use { sql ->
            sql.execute("INSERT INTO permissions VALUES (ARRAY['$study'::uuid], 'test-user', ARRAY['READ'])")
            sql.execute("""
                INSERT INTO webhook_registrations VALUES
                    ('$hook', '$study', 'https://example.invalid', ARRAY['STUDY_STATUS_CHANGED'], true, 'test')
            """)
        }
        service.updateStudy(db, study, StudyUpdate(lat = 32.5, lon = -97.25))
        assertEquals(32.5, loadLockedStudy(db, study).lat, 0.0)
        val cached = checkNotNull(StudyMapstore(pool).load(study))
        assertEquals(-97.25, cached.lon, 0.0)
        assertEquals(setOf(organization), cached.organizationIds)
        assertEquals(32.5, service.getOrgStudies(organization, 10, 0).single().lat, 0.0)
    }

    private fun checkLimits(pool: HikariDataSource, db: Connection, services: ControlServices, study: UUID) {
        val limits = services.limits
        val deadline = OffsetDateTime.parse("2020-01-01T00:00:00Z")
        val map = StudyLimitsMapstore(pool)
        map.store(study, StudyLimits(studyEnds = deadline))
        assertEquals(deadline, elapsedStudyEnd(db, study))
        check(study in limits.getStudiesExceedingDurationLimit())
        check(study in limits.getStudiesExcceedingDataRetentionPeriod())
        assertEquals(deadline, checkNotNull(map.load(study)).studyEnds)
        db.autoCommit = false
        PinnedPlatformConnection.committing(pool, db) {
            limits.setStudyLimits(db, study, StudyLimits(studyEnds = deadline))
            limits.setStudyLimits(db, study, StudyLimits())
        }
        db.autoCommit = true
        assertEquals(null, checkNotNull(map.load(study)).studyEnds)
    }

    private fun checkWebhooksAndLifecycle(db: Connection, services: ControlServices, study: UUID, hook: UUID) {
        val webhooks = services.webhooks
        check(webhooks.listWebhooks(study).single().enabled)
        assertEquals(
            1,
            webhooks.enqueueEvent(db, study, WebhookEventType.STUDY_STATUS_CHANGED, WebhookPayload.Test()),
        )
        assertEquals(202, webhooks.getDeliveries(study, hook).single().status)
        val deletion = mock<DataDeletionOrchestrator>()
        val ids = mock<HazelcastIdGenerationService>()
        whenever(ids.getNextId()).thenAnswer { UUID.randomUUID() }
        whenever(deletion.quarantineStudyAtomically(any(), any(), any(), any())).thenAnswer {
            val operation = UUID.randomUUID()
            it.getArgument<(Connection, UUID, Boolean) -> Unit>(3)(db, operation, true)
            operation
        }
        whenever(deletion.cancelStudyErasureAtomically(any(), any(), any())).thenAnswer {
            it.getArgument<(Connection, Int) -> Unit>(2)(db, 1)
            1
        }
        val lifecycle = StudyLifecycleService(
            services.resolver, services.service, mock(), ids, mock(), deletion, webhooks, services.limits,
        )
        lifecycle.requestStudyDeletion(study, "test-user")
        assertEquals(StudyLifecycleStatus.SCHEDULED_FOR_DELETION, lifecycle.getLifecycleStatus(study))
        lifecycle.cancelScheduledDeletion(study, "test-user")
        assertEquals(StudyLifecycleStatus.ACTIVE, lifecycle.getLifecycleStatus(study))
    }
}
