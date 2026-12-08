package com.openlattice.chronicle.services.delete

import com.geekbeast.configuration.postgres.PostgresFlavor
import com.geekbeast.jdbc.DataSourceManager
import com.openlattice.chronicle.auditing.AuditingManager
import com.openlattice.chronicle.configuration.ChronicleStorageConfiguration
import com.openlattice.chronicle.contract.ChronicleContractTestSchema
import com.openlattice.chronicle.contract.seedEnrolledParticipant
import com.openlattice.chronicle.storage.StorageResolver
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Before
import org.junit.After
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.testcontainers.containers.PostgreSQLContainer
import java.sql.Connection
import java.time.Clock
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Real erasure workers share inventory locks with other workers and queued ingestion writers. */
class StudyErasureFinalizerConcurrencyTest {
    private val context = RestoreContinuityFixture()
    @Before fun installFixtureContext() = context.installContext()
    @After fun restoreFixtureContext() = context.restoreContext()

    companion object {
        private const val BUFFER_DRAIN_NAME = "buffer-drain-lock-order"
        private const val BUFFER_DRAIN_BARRIER_KEY = 82420L
        private lateinit var postgres: PostgreSQLContainer<*>

        @BeforeClass
        @JvmStatic
        fun start() {
            postgres = ChronicleContractTestSchema.prodPostgresContainer("chronicle_finalizer_concurrency")
            postgres.start()
            ChronicleContractTestSchema.waitForQueryReady(postgres)
            ChronicleContractTestSchema.applyFrameworkSchemaAndMigrations(postgres)
        }

        @AfterClass
        @JvmStatic
        fun stop() {
            if (::postgres.isInitialized) postgres.stop()
        }
    }

    @Test
    fun `study finalization completes while another study holds a sensor writer lock`() {
        val erasedStudyId = UUID.randomUUID()
        val controlStudyId = UUID.randomUUID()
        val participantId = "control-participant-${UUID.randomUUID()}"
        val sampleId = UUID.randomUUID()
        val finalizerName = "finalizer-source-${UUID.randomUUID()}"
        val executor = Executors.newFixedThreadPool(2)
        pool(finalizerName).use { finalizerPool ->
            pool("finalizer-control-writer-${UUID.randomUUID()}").use { writerPool ->
                seedStudy(erasedStudyId)
                seedStudy(controlStudyId)
                val clock = Clock.systemUTC()
                val finalizer = DataDeletionOrchestrator(resolver(finalizerPool), mock<AuditingManager>(), clock)
                val operationId = finalizer.quarantineStudy(erasedStudyId, "finalizer-test", UUID.randomUUID())
                writerPool.connection.use { writer ->
                    writer.autoCommit = false
                    writer.createStatement().use { it.execute("LOCK TABLE ios_screen_time_usage IN ROW EXCLUSIVE MODE") }
                    val worker = executor.submit<Int> { finalizer.eraseNow(operationId, erasedStudyId, "finalizer-test"); 1 }
                    var insertStarted = false
                    try {
                        assertEquals("Finalization must finish while another study holds a writer lock", 1, worker.get(20, TimeUnit.SECONDS))
                        insertStarted = true
                        val insertion = executor.submit<Int> {
                            try {
                                val inserted = writer.prepareStatement("""
                                    INSERT INTO ios_screen_time_usage (study_id, participant_id, random_device_id, record_id,
                                        row_kind, captured_at, observation_start, observation_end, timezone,
                                        app_name, duration_seconds)
                                    VALUES (?, ?, ?, ?, 'application', now(),
                                        now() - interval '1 hour', now(), 'UTC', 'Fixture', 60)
                                """.trimIndent()).use { statement ->
                                    statement.setObject(1, controlStudyId)
                                    statement.setString(2, participantId)
                                    statement.setObject(3, UUID.randomUUID())
                                    statement.setObject(4, sampleId)
                                    statement.executeUpdate()
                                }
                                writer.commit()
                                inserted
                            } catch (failure: Throwable) {
                                writer.rollback()
                                throw failure
                            }
                        }
                        assertEquals("control-study ingestion failed behind the finalizer", 1, insertion.get(20, TimeUnit.SECONDS))
                        assertEquals("finalizer failed while the control-study source writer was queued", 1, worker.get(20, TimeUnit.SECONDS))
                        assertEquals("COMPLETED", finalizer.getOperation(operationId).status)
                        postgres.createConnection("").use { observer ->
                            observer.prepareStatement("""
                                SELECT (SELECT count(*) FROM ios_screen_time_usage WHERE study_id = ?),
                                    (SELECT count(*) FROM data_deletion_tombstones WHERE operation_id = ?)
                            """.trimIndent()).use { statement ->
                                statement.setObject(1, controlStudyId)
                                statement.setObject(2, operationId)
                                statement.executeQuery().use { rows ->
                                    assertTrue(rows.next())
                                    assertEquals(1L, rows.getLong(1))
                                    assertEquals(1L, rows.getLong(2))

                                }
                            }
                        }
                    } finally {
                        if (!insertStarted) writer.rollback()
                        executor.shutdownNow()
                        assertTrue("writer and finalizer did not stop", executor.awaitTermination(20, TimeUnit.SECONDS))
                    }
                }
            }
        }
    }

    @Test
    fun `queued study finalizer and another study drain follow one table lock order`() {
        val erasedStudy = UUID.randomUUID()
        val bufferedStudy = UUID.randomUUID()
        val participant = "buffer-lock-order"
        val finalizerName = "buffer-finalizer-${UUID.randomUUID()}"
        val executor = Executors.newFixedThreadPool(2)
        withPoolsAndBarrier(finalizerName, BUFFER_DRAIN_NAME) { finalizerPool, drainPool, observer ->
            seedStudy(erasedStudy); seedStudy(bufferedStudy)
            postgres.createConnection("").use { seedEnrolledParticipant(it, bufferedStudy, participant) }
            val finalizer = DataDeletionOrchestrator(resolver(finalizerPool), mock<AuditingManager>(),
                Clock.systemUTC())
            val operation = finalizer.quarantineStudy(erasedStudy, "order-test", UUID.randomUUID())
            val drain = com.openlattice.chronicle.services.upload.AppDataUploadService(resolver(drainPool), mock())
            val event = com.openlattice.chronicle.android.ChronicleUsageEvent(studyId = bufferedStudy,
                participantId = participant, appPackageName = "com.example.order", interactionType = "Move to Foreground",
                timestamp = java.time.OffsetDateTime.now(), timezone = "UTC", user = "", applicationLabel = "Order",
                clientEventId = UUID.randomUUID(), usageIdentityVersion = 2, uncertainReread = false)
            assertEquals(setOf(event.clientEventId),
                drain.uploadAndroidUsageEvents(bufferedStudy, participant, UUID.randomUUID(), listOf(event)))
            installBufferDrainBarrier(observer)
            val draining = executor.submit {
                com.openlattice.chronicle.storage.rls.RLSRequestContext.withSystemContext {
                    drain.drainEventStorage()
                }
            }
            try {
                awaitQueryLock(observer, BUFFER_DRAIN_NAME, "%DELETE FROM upload_buffer%")
                val worker = executor.submit<Int> { finalizer.eraseNow(operation, erasedStudy, "order-test"); 1 }
                assertEquals("An unrelated drain must not block erasure", 1, worker.get(10, TimeUnit.SECONDS))
                observer.createStatement().use { it.execute("SELECT pg_advisory_unlock($BUFFER_DRAIN_BARRIER_KEY)") }
                draining.get(10, TimeUnit.SECONDS)
                assertEquals(1, worker.get(10, TimeUnit.SECONDS))
                assertEquals("COMPLETED", finalizer.getOperation(operation).status)
                assertUsageDrained(observer, bufferedStudy)
            } finally {
                observer.createStatement().use { it.execute("SELECT pg_advisory_unlock($BUFFER_DRAIN_BARRIER_KEY)") }
                executor.shutdownNow()
                assertTrue("drain and finalizer did not stop", executor.awaitTermination(20, TimeUnit.SECONDS))
                observer.createStatement().use { statement ->
                    statement.execute("DROP TRIGGER hold_buffer_drain ON upload_buffer")
                    statement.execute("DROP FUNCTION hold_buffer_drain()")
                }
            }
        }
    }

    private fun installBufferDrainBarrier(connection: Connection) {
        connection.createStatement().use { statement ->
            statement.execute("""CREATE FUNCTION hold_buffer_drain() RETURNS trigger LANGUAGE plpgsql AS ${'$'}${'$'}
                BEGIN IF current_setting('application_name') = '$BUFFER_DRAIN_NAME' THEN
                    PERFORM pg_advisory_xact_lock($BUFFER_DRAIN_BARRIER_KEY);
                END IF; RETURN NULL; END ${'$'}${'$'}""")
            statement.execute("""CREATE TRIGGER hold_buffer_drain AFTER DELETE ON upload_buffer
                FOR EACH STATEMENT EXECUTE FUNCTION hold_buffer_drain()""")
            statement.execute("SELECT pg_advisory_lock($BUFFER_DRAIN_BARRIER_KEY)")
        }
    }

    private fun assertUsageDrained(connection: Connection, study: UUID) {
        connection.prepareStatement("SELECT count(*) FROM chronicle_usage_events WHERE study_id = ?").use { statement ->
            statement.setString(1, study.toString())
            statement.executeQuery().use { rows ->
                assertTrue(rows.next())
                assertEquals(1L, rows.getLong(1))
            }
        }
    }

    @Test
    fun `a study arriving after the fence census waits for the next drain`() {
        val first = UUID.randomUUID()
        val arrived = UUID.randomUUID()
        seedStudy(first)
        seedStudy(arrived)
        fun enqueue(study: UUID) = postgres.createConnection("").use { writer ->
            writer.prepareStatement("""INSERT INTO upload_buffer
                (study_id, participant_id, upload_type, data, uploaded_at, random_device_id)
                VALUES (?, 'census-test', 'Android', '[]'::jsonb, now(), ?)""").use {
                it.setObject(1, study)
                it.setObject(2, UUID.randomUUID())
                it.executeUpdate()
            }
        }
        enqueue(first)
        val drainName = "census-drain-${UUID.randomUUID()}"
        val executor = Executors.newSingleThreadExecutor()
        pool(drainName).use { drainPool -> drainPool.connection.use { owner ->
            owner.autoCommit = false
            val fenced = postgres.createConnection("").use { barrier ->
                barrier.autoCommit = false
                com.openlattice.chronicle.storage.DeletionStudyFence.exclusive(barrier, first)
                val census = executor.submit<List<UUID>> {
                    com.openlattice.chronicle.storage.DeletionTableLockOrder.lockDrain(owner, "chronicle_usage_events")
                }
                try {
                    // Pause after the census, before the fenced-study filter limits the claim.
                    awaitQueryLock(barrier, drainName, "%pg_advisory_xact_lock_shared%")
                    enqueue(arrived)
                    barrier.commit()
                    census.get(10, TimeUnit.SECONDS)
                } finally {
                    barrier.rollback()
                    executor.shutdownNow()
                    assertTrue("census drain did not stop", executor.awaitTermination(20, TimeUnit.SECONDS))
                }
            }
            fun claim(studies: List<UUID>): List<UUID> = owner.createStatement().use { statement ->
                statement.executeQuery(com.openlattice.chronicle.storage.ChroniclePostgresTables.getMoveSql(
                    128, com.openlattice.chronicle.services.upload.UploadType.Android, studies,
                )).use { rows -> buildList { while (rows.next()) add(rows.getObject("study_id", UUID::class.java)) } }
            }
            val firstClaim = claim(fenced)
            assertTrue(first in firstClaim)
            assertFalse(arrived in firstClaim)
            owner.commit()
            val nextFenced = com.openlattice.chronicle.storage.DeletionTableLockOrder.lockDrain(owner, "chronicle_usage_events")
            assertTrue(arrived in claim(nextFenced))
            owner.commit()
        } }
    }

    private fun awaitQueryLock(connection: Connection, applicationName: String, queryPattern: String) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        connection.prepareStatement(
            "SELECT EXISTS (SELECT 1 FROM pg_stat_activity WHERE application_name = ? AND wait_event_type = 'Lock' AND query LIKE ?)").use {
            it.setString(1, applicationName); it.setString(2, queryPattern)
            while (System.nanoTime() < deadline) {
                connection.createStatement().use { statement -> statement.execute("SELECT pg_stat_clear_snapshot()") }
                it.executeQuery().use { rows -> if (rows.next() && rows.getBoolean(1)) return }
                Thread.sleep(10)
            }
        }
        throw AssertionError("Expected queued lock for $applicationName")
    }

    @Test
    fun `two study finalizers queued at the table inventory lock both complete`() {
        val firstStudyId = UUID.randomUUID()
        val secondStudyId = generateSequence(UUID::randomUUID).first {
            Math.floorMod(it.hashCode(), 256) != Math.floorMod(firstStudyId.hashCode(), 256)
        }
        val firstName = "finalizer-first-${UUID.randomUUID()}"
        val secondName = "finalizer-second-${UUID.randomUUID()}"
        val barrierKey = UUID.randomUUID().mostSignificantBits
        val executor = Executors.newFixedThreadPool(2)
        withPoolsAndBarrier(firstName, secondName) { firstPool, secondPool, barrier ->
            val clock = Clock.systemUTC()
            val first = DataDeletionOrchestrator(resolver(firstPool), mock<AuditingManager>(), clock)
            val second = DataDeletionOrchestrator(resolver(secondPool), mock<AuditingManager>(), clock)
            seedStudy(firstStudyId)
            seedStudy(secondStudyId)
            val firstOperationId = first.quarantineStudy(firstStudyId, "finalizer-test", UUID.randomUUID())
            val secondOperationId = second.quarantineStudy(secondStudyId, "finalizer-test", UUID.randomUUID())
            installFinalizationBarrier(barrier, barrierKey)
            barrier.createStatement().use { it.execute("SELECT pg_advisory_lock($barrierKey)") }
            try {
                val firstWorker = executor.submit<Int> { first.eraseNow(firstOperationId, firstStudyId, "finalizer-test"); 1 }
                awaitFinalizationBarrier(barrier, firstName)
                val secondWorker = executor.submit<Int> { second.eraseNow(secondOperationId, secondStudyId, "finalizer-test"); 1 }
                awaitFinalizationBarrier(barrier, secondName)
                // Both are now in completeOperation.
                barrier.createStatement().use { it.execute("SELECT pg_advisory_unlock($barrierKey)") }
                assertEquals("first finalizer failed", 1, firstWorker.get(20, TimeUnit.SECONDS))
                assertEquals("second finalizer failed", 1, secondWorker.get(20, TimeUnit.SECONDS))
                assertEquals("COMPLETED", first.getOperation(firstOperationId).status)
                assertEquals("COMPLETED", second.getOperation(secondOperationId).status)
                assertEquals(2L, tombstoneCount(barrier, firstOperationId, secondOperationId))
            } finally {
                barrier.createStatement().use { it.execute("SELECT pg_advisory_unlock($barrierKey)") }
                executor.shutdownNow()
                assertTrue("finalizers did not stop", executor.awaitTermination(20, TimeUnit.SECONDS))
                restoreLockFunction(barrier)
            }
        }
    }

    private fun withPoolsAndBarrier(
        firstName: String,
        secondName: String,
        block: (HikariDataSource, HikariDataSource, Connection) -> Unit,
    ) = pool(firstName).use { firstPool ->
        pool(secondName).use { secondPool -> postgres.createConnection("").use { block(firstPool, secondPool, it) } }
    }

    private fun tombstoneCount(connection: Connection, vararg operationIds: UUID): Long =
        connection.prepareStatement("SELECT count(*) FROM data_deletion_tombstones WHERE operation_id = ANY(?)").use { statement ->
            statement.setArray(1, connection.createArrayOf("uuid", arrayOf<Any>(*operationIds)))
            statement.executeQuery().use { rows -> check(rows.next()); rows.getLong(1) }
        }

    private fun pool(name: String): HikariDataSource = HikariDataSource(HikariConfig().apply {
        jdbcUrl = postgres.jdbcUrl
        username = postgres.username
        password = postgres.password
        maximumPoolSize = 3
        minimumIdle = 0
        addDataSourceProperty("ApplicationName", name)
        connectionInitSql = "SET statement_timeout = '15s'; SET deadlock_timeout = '100ms'"
    })

    private fun resolver(pool: HikariDataSource): StorageResolver {
        val manager = mock<DataSourceManager>()
        whenever(manager.getDataSource(any())).thenReturn(pool)
        whenever(manager.getFlavor(any())).thenReturn(PostgresFlavor.VANILLA)
        return StorageResolver(manager, ChronicleStorageConfiguration(defaultEventStorage = "default"))
    }

    private fun seedStudy(studyId: UUID) {
        postgres.createConnection("").use { connection ->
            connection.prepareStatement("INSERT INTO studies (study_id, title) VALUES (?, 'finalizer concurrency')").use { statement ->
                statement.setObject(1, studyId)
                statement.executeUpdate()
            }
        }
    }

    private fun installFinalizationBarrier(connection: Connection, barrierKey: Long) {
        connection.createStatement().use { statement ->
            statement.execute("ALTER FUNCTION chronicle_lock_study_table_for_erasure(text, uuid) RENAME TO finalizer_original_study_table_lock")
            statement.execute("""
                CREATE FUNCTION chronicle_lock_study_table_for_erasure(target_table text, target_study_id uuid)
                RETURNS void LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, public AS ${'$'}${'$'}
                BEGIN
                    PERFORM pg_advisory_xact_lock_shared($barrierKey);
                    PERFORM public.finalizer_original_study_table_lock(target_table, target_study_id);
                END;
                ${'$'}${'$'}
            """.trimIndent())
            statement.execute("REVOKE ALL ON FUNCTION chronicle_lock_study_table_for_erasure(text, uuid) FROM PUBLIC")
            statement.execute("GRANT EXECUTE ON FUNCTION chronicle_lock_study_table_for_erasure(text, uuid) TO chronicle_app")
        }
    }

    private fun restoreLockFunction(connection: Connection) {
        connection.createStatement().use { statement ->
            statement.execute("DROP FUNCTION chronicle_lock_study_table_for_erasure(text, uuid)")
            statement.execute("ALTER FUNCTION finalizer_original_study_table_lock(text, uuid) RENAME TO chronicle_lock_study_table_for_erasure")
        }
    }

    private fun awaitFinalizationBarrier(connection: Connection, applicationName: String) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        connection.prepareStatement("""
            SELECT EXISTS (
                SELECT 1 FROM pg_stat_activity
                WHERE application_name = ? AND wait_event_type = 'Lock'
                  AND query LIKE 'SELECT chronicle_lock_study_table_for_erasure%'
            )
        """.trimIndent()).use { statement ->
            statement.setString(1, applicationName)
            while (System.nanoTime() < deadline) {
                statement.executeQuery().use { rows ->
                    if (rows.next() && rows.getBoolean(1)) return
                }
                Thread.sleep(10)
            }
        }
        throw AssertionError("Expected $applicationName queued at the final study-table inventory lock")
    }
}
