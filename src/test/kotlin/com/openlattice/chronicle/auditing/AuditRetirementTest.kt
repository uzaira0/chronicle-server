package com.openlattice.chronicle.auditing

import com.geekbeast.configuration.postgres.PostgresFlavor
import com.openlattice.chronicle.ScopedLogCapture
import com.openlattice.chronicle.awaitSessionsBlockedBy
import com.openlattice.chronicle.authorization.AclKey
import com.openlattice.chronicle.authorization.Principal
import com.openlattice.chronicle.authorization.PrincipalType
import com.openlattice.chronicle.storage.PinnedPlatformConnection
import com.openlattice.chronicle.storage.ResolvedStorage
import com.openlattice.chronicle.storage.StorageResolver
import com.zaxxer.hikari.HikariDataSource
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.time.Duration
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

class AuditRetirementTest {
    /** run-fresh.sh only. Keep the legacy table intact but unavailable to every writer. */
    @Test fun directAuditSurvivesReplayAndOwnerRollbackWithoutBuffer() {
        val port = System.getenv("STORAGE_FRESH_PORT")
        assumeNotNull(port)
        val url = "jdbc:postgresql://127.0.0.1:${port.toInt()}/chronicle_fresh"
        val pass = System.getenv("POSTGRES_PASSWORD")
        DriverManager.getConnection(url, "fresh_owner", pass).use { observer ->
            observer.autoCommit = false
            observer.transactionIsolation = Connection.TRANSACTION_READ_COMMITTED
            val buffered = lockBuffer(observer)
            HikariDataSource().use { pool ->
                pool.jdbcUrl = url
                pool.username = "fresh_owner"
                pool.password = pass
                pool.connectionInitSql = "SET ROLE chronicle_app; SET lock_timeout = '10s'"
                pool.maximumPoolSize = 2
                pool.addDataSourceProperty("reWriteBatchedInserts", "true")
                val resolver = mock<StorageResolver>()
                whenever(resolver.getPlatformStorage()).thenReturn(pool)
                whenever(resolver.getAuditStorage()).thenReturn(ResolvedStorage(PostgresFlavor.VANILLA, pool))
                val writer = PostgresAuditingManager(resolver)
                val success = AuditableEvent(
                    AclKey(UUID.randomUUID()), UUID.randomUUID(), Principal(PrincipalType.USER, "fixture"),
                    AuditEventType.UPDATE_STUDY, "Café", UUID.randomUUID(), UUID.randomUUID(),
                    data = mapOf("note" to "☕\nline"), timestamp = OffsetDateTime.parse("2026-12-13T14:15:16.123456-06:00"),
                    request = AuditRequest("fixture-ref", "fixture-agent", "/fixture", "PATCH"),
                )
                val denial = success.copy(eventType = AuditEventType.ACCESS_DENIED, eventId = UUID.randomUUID(), request = null)
                verifyOwnerRollback(pool, writer, observer, success, denial)
                verifyReporting(pool, writer, observer, success, denial)
                assertEquals(0, writer.recordEvents(listOf(denial)))
                val collision = assertThrows(SQLException::class.java) {
                    writer.recordEvents(listOf(denial.copy(data = mapOf("note" to "changed"))))
                }
                assertEquals("23505", collision.sqlState)
                verifyRow(observer, denial)
                if (buffered) verifyForwardedConflict(observer, success)
                verifyConcurrentReplay(pool, writer, observer, success.copy(eventId = UUID.randomUUID()), conflict = false)
                verifyConcurrentReplay(pool, writer, observer, success.copy(eventId = UUID.randomUUID()), conflict = true)

                verifyDeletionKey(writer, observer, denial)
            }
        }
    }

    private fun lockBuffer(observer: Connection): Boolean = observer.createStatement().use { sql ->
        sql.execute("SET LOCAL lock_timeout = '1s'")
        val exists = sql.executeQuery("SELECT to_regclass('public.audit_buffer') IS NOT NULL").use {
            check(it.next())
            it.getBoolean(1)
        }
        if (exists) sql.execute("LOCK TABLE public.audit_buffer IN ACCESS EXCLUSIVE MODE")
        exists
    }

    private fun verifyOwnerRollback(
        pool: HikariDataSource, writer: PostgresAuditingManager, observer: Connection,
        success: AuditableEvent, denial: AuditableEvent,
    ) {
        pool.connection.use { owner ->
            owner.autoCommit = false
            PinnedPlatformConnection.committing(pool, owner, commitWhen = { false }) {
                writer.recordEvents(listOf(success, denial))
                verifyRow(observer, success, present = false)
                verifyRow(observer, denial)
            }
            verifyRow(observer, success, present = false)
            verifyRow(observer, denial)
            repeat(2) {
                PinnedPlatformConnection.committing(pool, owner) {
                    writer.recordEvents(owner, listOf(success))
                }
                verifyRow(observer, success)
            }
        }
    }

    private fun verifyDeletionKey(writer: PostgresAuditingManager, observer: Connection, denial: AuditableEvent) {
        // An outbox retry has a fresh audit UUID and the same stable deletion key.
        val deletion = denial.copy(eventId = UUID.randomUUID(),
            data = denial.data + ("deletionAuditEventId" to UUID.randomUUID().toString()))
        ScopedLogCapture("AUDIT").use { capture ->
            assertEquals(1, writer.recordEvents(listOf(deletion)))
            assertEquals(0, writer.recordEvents(listOf(deletion.copy(eventId = UUID.randomUUID()))))
            assertTrue(capture.messages.single().contains(deletion.eventId.toString()))
        }
        verifyRow(observer, deletion)
    }

    private fun verifyReporting(
        pool: HikariDataSource, writer: PostgresAuditingManager, observer: Connection,
        success: AuditableEvent, denial: AuditableEvent,
    ) {
        val staged = success.copy(eventId = UUID.randomUUID())
        val independent = denial.copy(eventId = UUID.randomUUID())
        val mixed = listOf(success, staged, staged, denial, independent, independent)
        ScopedLogCapture("AUDIT").use { capture ->
            pool.connection.use { owner ->
                owner.autoCommit = false
                PinnedPlatformConnection.committing(pool, owner, commitWhen = { false }) {
                    assertEquals(2, writer.recordEvents(mixed))
                    assertTrue(capture.messages.single().contains(independent.eventId.toString()))
                }
                verifyRow(observer, staged, present = false)
                verifyRow(observer, independent)
                assertEquals(1, capture.messages.size)
                PinnedPlatformConnection.committing(pool, owner) {
                    assertEquals(1, writer.recordEvents(mixed))
                    assertEquals(0, writer.recordEvents(owner, listOf(staged, success)))
                    assertEquals(1, capture.messages.size)
                }
                verifyRow(observer, staged)
                assertEquals(2, capture.messages.size)
                assertTrue(capture.messages.last().contains(staged.eventId.toString()))
            }
        }
    }

    private fun verifyConcurrentReplay(
        pool: HikariDataSource, writer: PostgresAuditingManager, observer: Connection,
        event: AuditableEvent, conflict: Boolean,
    ) {
        val replay = if (conflict) event.copy(request = null) else event
        Executors.newSingleThreadExecutor().use { executor ->
            pool.connection.use { owner ->
                owner.autoCommit = false
                val waiting = PinnedPlatformConnection.committing(pool, owner) {
                    writer.recordEvents(owner, listOf(event))
                    val task = executor.submit<Int> {
                        writer.recordObservations(AuditObservation.CommittedEffect(listOf(replay)))
                    }
                    awaitSessionsBlockedBy(owner, 1, Duration.ofSeconds(5))
                    task
                }
                if (conflict) {
                    val failure = assertThrows(ExecutionException::class.java) { waiting.get(10, TimeUnit.SECONDS) }
                    assertEquals("23505", (failure.cause as SQLException).sqlState)
                } else {
                    assertEquals(0, waiting.get(10, TimeUnit.SECONDS))
                }
            }
        }
        verifyRow(observer, event)
    }

    private fun verifyForwardedConflict(db: Connection, event: AuditableEvent) {
        val before = db.setSavepoint()
        val failure = assertThrows(SQLException::class.java) {
            db.prepareStatement("""
                INSERT INTO public.audit_buffer (acl_key, id, principal_type, principal_id, audit_event_type,
                    study_id, organization_id, description, data, event_timestamp, event_id,
                    client_ip_ref, user_agent, request_path, request_method)
                SELECT object_acl_key_hex, principal_securable_id::text, principal_type, principal_id, action,
                    study_id::text, organization_id::text, 'changed', details::text, occurred_at, event_id,
                    client_ip_ref, user_agent, request_path, request_method FROM public.audit WHERE event_id = ?
            """).use { sql ->
                sql.setObject(1, event.eventId)
                sql.executeUpdate()
            }
        }
        db.rollback(before)
        assertEquals("23505", failure.sqlState)
        verifyRow(db, event)
    }

    private fun verifyRow(db: Connection, event: AuditableEvent, present: Boolean = true) {
        db.prepareStatement("""
            SELECT object_acl_key_hex, principal_securable_id, principal_type, principal_id, action,
                   study_id, organization_id, description, details->>'note', occurred_at, event_id,
                   client_ip_ref, user_agent, request_path, request_method
            FROM public.audit WHERE event_id = ?
        """).use { sql ->
            sql.setObject(1, event.eventId)
            sql.executeQuery().use { rows ->
                if (!present) return assertFalse(rows.next())
                assertTrue(rows.next())
                assertEquals(event.aclKey.index, rows.getString(1))
                assertEquals(event.securablePrincipalId, rows.getObject(2))
                assertEquals(event.principal.type.name, rows.getString(3))
                assertEquals(event.principal.id, rows.getString(4))
                assertEquals(event.eventType.name, rows.getString(5))
                assertEquals(event.study, rows.getObject(6))
                assertEquals(event.organization, rows.getObject(7))
                assertEquals(event.description, rows.getString(8))
                assertEquals(event.data["note"], rows.getString(9))
                assertEquals(event.timestamp.toInstant(), rows.getObject(10, OffsetDateTime::class.java).toInstant())
                assertEquals(event.eventId, rows.getObject(11))
                assertEquals(event.request?.clientIpRef, rows.getString(12))
                assertEquals(event.request?.userAgent, rows.getString(13))
                assertEquals(event.request?.path, rows.getString(14))
                assertEquals(event.request?.method, rows.getString(15))
                assertFalse(rows.next())
            }
        }
    }
}
