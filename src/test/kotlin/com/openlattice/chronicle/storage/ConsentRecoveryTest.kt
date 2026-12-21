package com.openlattice.chronicle.storage

import com.openlattice.chronicle.testing.executeFixture
import com.openlattice.chronicle.testing.queryFixture
import com.openlattice.chronicle.testing.updateFixture
import com.openlattice.chronicle.auditing.AuditingManager
import com.openlattice.chronicle.configuration.ErrorSanitizationConfig
import com.openlattice.chronicle.controllers.ChronicleServerExceptionHandler
import com.openlattice.chronicle.services.delete.DeletionErasureOperations
import com.openlattice.chronicle.services.delete.DeletionOperationQueries
import com.openlattice.chronicle.services.delete.DeletionOperationRepository
import com.zaxxer.hikari.HikariDataSource
import org.mockito.Mockito.`when`
import org.slf4j.LoggerFactory
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.Assume.assumeNotNull
import com.openlattice.chronicle.services.participantaccess.EnrollmentAccessCodeQuery
import com.openlattice.chronicle.services.participantaccess.EnrollmentAttemptBinding
import com.openlattice.chronicle.services.participantaccess.EnrollmentAttemptRepository
import java.sql.DriverManager
import java.time.OffsetDateTime
import java.time.temporal.ChronoUnit
import java.util.UUID
import org.mockito.Mockito.mock

class ConsentRecoveryTest {
    @Test fun pendingCopyAsksForProtectedRetry() {
        val handler = ChronicleServerExceptionHandler(mock(AuditingManager::class.java), ErrorSanitizationConfig())
        val reply = handler.consentCopyPending(ConsentCopyPending())
        assertEquals(503, reply.statusCode.value())
        assertEquals("5", reply.headers.getFirst("Retry-After"))
        assertEquals("SERVICE_UNAVAILABLE", reply.body?.get("type"))
    }

    private fun open(): java.sql.Connection {
        val fresh = System.getenv("STORAGE_FRESH_PORT")
        val port = fresh ?: System.getenv("CONSENT_FIXTURE_PORT")
        assumeNotNull(port)
        val url = "jdbc:postgresql://127.0.0.1:${port.toInt()}/chronicle_fresh?socketTimeout=15"
        val owner = if (fresh == null) "testuser" else "fresh_owner"
        return DriverManager.getConnection(url, owner, System.getenv("POSTGRES_PASSWORD"))
    }

    @Test fun studyWorkerIncludesStorageStepsInCompletionProof() {
        val study = UUID.randomUUID()
        val key = UUID.randomUUID()
        val queries = DeletionOperationQueries({ OffsetDateTime.now() }) { _, _, _, _, _, _, _ -> }
        fun worker() = open().also { app ->
            app.createStatement().use {
                it.execute("SET ROLE chronicle_app; SET app.is_admin='true'; SET app.is_deletion_worker='true'")
            }
        }
        open().use { writer ->
            writer.createStatement().use { sql ->
                sql.executeFixture("INSERT INTO studies(study_id,title) VALUES (?,'Erasure fixture')", study)
                val claim = worker().use { app ->
                    app.autoCommit = false
                    fun request() = queries.createStudyQuarantine(app, study, "fixture", key, OffsetDateTime.now())
                    val operation = request().operationId
                    app.commit()
                    assertEquals(operation, request().operationId)
                    app.commit()
                    assertQuarantinedBeforeStart(sql, study, operation)
                    val lease = checkNotNull(queries.claimIn(app, DeletionOperationRepository.ERASABLE_SQL, operation, null))
                    assertEquals(1, sql.updateFixture(
                        "UPDATE consent_recovery_outbox SET durable_at=clock_timestamp() WHERE event_id=?", operation,
                    ))
                    ConsentRecovery.eraseStorage(app, operation, lease.leaseToken)
                    app.commit()
                    lease
                }
                val pool = mock(HikariDataSource::class.java)
                `when`(pool.connection).thenAnswer { worker() }
                val resolver = mock(StorageResolver::class.java)
                `when`(resolver.getPlatformStorage()).thenReturn(pool)
                val erasure = DeletionErasureOperations(resolver, { OffsetDateTime.now() }, LoggerFactory.getLogger(javaClass))
                val step = "operation_id=? AND asset_id='storage:streams'"
                assertEquals(1, sql.updateFixture("UPDATE data_deletion_steps SET residual_rows=NULL WHERE $step", claim.operation.operationId))
                org.junit.Assert.assertThrows(IllegalStateException::class.java) { erasure.eraseStudy(claim) }
                assertEquals(1, sql.updateFixture("UPDATE data_deletion_steps SET residual_rows=0 WHERE $step", claim.operation.operationId))
                erasure.eraseStudy(claim)
                erasure.completeOperation(claim, null)
                sql.queryFixture("""
                    SELECT o.status FROM data_deletion_operations o
                    JOIN data_deletion_tombstones t USING (operation_id,proof_hash)
                    JOIN data_deletion_steps s USING (operation_id)
                    WHERE operation_id=? AND s.asset_id='storage:streams'
                      AND s.residual_rows=0 AND NOT EXISTS (SELECT FROM studies WHERE study_id=?)
                """.trimIndent(), claim.operation.operationId, study) { rows ->
                    check(rows.next())
                    assertEquals("COMPLETED", rows.getString(1))
                }
            }
        }
    }

    private fun assertQuarantinedBeforeStart(sql: java.sql.Statement, study: UUID, operation: UUID) {
        // A deletion request is still cancellable. Only an owner's start queues a recovery copy.
        sql.queryFixture("""
            SELECT o.status FROM data_deletion_operations o JOIN studies s USING (study_id)
            WHERE o.operation_id=? AND o.study_id=? AND o.started_at IS NULL
              AND NOT EXISTS (
                  SELECT FROM consent_recovery_outbox WHERE study_id=? AND kind='ERASURE'
              )
        """.trimIndent(), operation, study, study) { rows ->
            check(rows.next()) { "Expected an unstarted study deletion without an erasure copy" }
            assertEquals("QUARANTINED", rows.getString(1))
        }
    }

    /** Run against an isolated fresh PG19 baseline. The second connection models only the durable writer. */
    @Test fun committedAttemptWaitsForCopyAndStartsOneReplayWindow() {
        val study = UUID.randomUUID()
        val device = UUID.randomUUID()
        val code = UUID.randomUUID()
        val attempt = UUID.randomUUID()
        val candidate = UUID.randomUUID()
        val now = OffsetDateTime.now().truncatedTo(ChronoUnit.MICROS)
        val binding = EnrollmentAttemptBinding(attempt, study, "pending", "a".repeat(64), device,
            "b".repeat(64), "c".repeat(64), "d".repeat(64), 1, "1", emptySet(), emptySet())
        open().use { app ->
            open().use { writer ->
                writer.createStatement().use { sql ->
                    sql.executeFixture("""
                        INSERT INTO studies(study_id,title) VALUES (?,'Consent fixture');
                        INSERT INTO candidates(candidate_id) VALUES (?);
                        INSERT INTO study_participants(study_id,participant_id,candidate_id,participation_status)
                        VALUES (?,'pending',?,'ENROLLED');
                        INSERT INTO participant_form_access_codes(access_code_id,token_hash,study_id,participant_id,
                            form_kind,issuer_type,issued_by,expires_at)
                        VALUES (?,decode(repeat('ab',32),'hex'),?,'pending','ENROLLMENT','RESEARCHER','fixture',now()+interval '1 hour')
                    """.trimIndent(), study, candidate, study, candidate, code, study)
                    authorizeApp(app, study)
                    app.autoCommit = false
                    check(EnrollmentAttemptRepository(app).bindEnrollmentAttempt(code, binding, now, now.plusHours(24)))
                    check(!ConsentRecovery.activate(app, attempt, now.plusHours(24)))
                    val approve = "UPDATE consent_recovery_outbox SET durable_at=clock_timestamp() WHERE event_id=?"
                    assertEquals(0, sql.updateFixture(approve, attempt))
                    app.commit()
                    val query = EnrollmentAccessCodeQuery(ByteArray(32) { 0xab.toByte() }, study, "pending")
                    val attempts = EnrollmentAttemptRepository(app)
                    val receipt = checkNotNull(attempts.loadAttempt(query)?.receipt)
                    check(receipt.accepts(binding, now.plusDays(3)))
                    check(!receipt.accepts(binding.copy(attemptId = UUID.randomUUID()), now.plusDays(3)))
                    check(attempts.loadForRequest(query, now.plusDays(3))?.committedBinding == binding)
                    check(!ConsentRecovery.activate(app, attempt, now.plusDays(4)))
                    app.commit()
                    assertEquals(1, sql.updateFixture(approve, attempt))
                    check(ConsentRecovery.activate(app, attempt, now.plusDays(4)))
                    app.commit()
                    check(ConsentRecovery.activate(app, attempt, now.plusDays(5)))
                    check(attempts.loadForRequest(query, now.plusDays(4)) == null)
                    app.commit()
                    checkReplayWindow(sql, code, now)
                }
            }
        }
    }

    private fun authorizeApp(app: java.sql.Connection, study: UUID) =
        app.createStatement().use { it.execute("SET ROLE chronicle_app; SET app.authorized_studies = '$study'") }

    private fun checkReplayWindow(sql: java.sql.Statement, code: UUID, now: OffsetDateTime) {
        sql.executeQuery("SELECT enrollment_replay_expires_at FROM participant_form_access_codes WHERE access_code_id='$code'")
            .use { rows ->
                check(rows.next())
                assertEquals(now.plusDays(4).toInstant(), rows.getObject(1, OffsetDateTime::class.java).toInstant())
            }
    }
}
