package com.openlattice.chronicle.auditing

import com.geekbeast.configuration.postgres.PostgresFlavor
import com.geekbeast.postgres.streams.BasePostgresIterable
import com.geekbeast.postgres.streams.StatementHolder
import com.openlattice.chronicle.audit.AuditService
import com.openlattice.chronicle.audit.DownloadAuditInterceptor
import com.openlattice.chronicle.audit.auditDownload
import com.openlattice.chronicle.converters.PostgresDownloadCsvHttpMessageConverter
import com.openlattice.chronicle.converters.PostgresDownloadWrapper
import jakarta.servlet.Filter
import jakarta.servlet.http.HttpServletResponse
import jakarta.servlet.http.HttpServletResponseWrapper
import org.springframework.web.servlet.ModelAndView
import java.sql.Connection
import java.io.IOException
import java.sql.ResultSet
import java.util.function.Supplier
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController
import com.hazelcast.core.HazelcastInstance
import com.hazelcast.map.IMap
import com.openlattice.chronicle.authorization.AclKey
import com.openlattice.chronicle.authorization.JwtBlocklist
import com.openlattice.chronicle.authorization.Principal
import com.openlattice.chronicle.authorization.PrincipalType
import com.openlattice.chronicle.storage.PinnedPlatformConnection
import com.openlattice.chronicle.storage.ResolvedStorage
import com.openlattice.chronicle.storage.StorageResolver
import com.zaxxer.hikari.HikariDataSource
import java.sql.DriverManager
import java.time.Instant
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

class FreshAuditTest {
    /** Only the disposable run-fresh.sh database. Exercise bindings with the request role. */
    @Test fun typedAuditAndSessionStateSurviveRetries() {
        val port = System.getenv("STORAGE_FRESH_PORT")
        assumeNotNull(port)
        val url = "jdbc:postgresql://127.0.0.1:${port.toInt()}/chronicle_fresh"
        val pass = System.getenv("POSTGRES_PASSWORD")
        HikariDataSource().use { pool ->
            pool.jdbcUrl = url
            pool.username = "fresh_owner"
            pool.password = pass
            pool.connectionInitSql = "SET ROLE chronicle_app; SET app.is_admin = true"
            pool.maximumPoolSize = 2
            val resolver = mock<StorageResolver>()
            val store = ResolvedStorage(PostgresFlavor.VANILLA, pool)
            whenever(resolver.getPlatformStorage()).thenReturn(pool)
            whenever(resolver.getDefaultPlatformStorage()).thenReturn(store)
            whenever(resolver.getAuditStorage()).thenReturn(store)
            val audit = PostgresAuditingManager(resolver)
            recordTypedEvents(pool, url, pass, audit)
            checkSessionState(resolver)
        }
    }

    private fun recordTypedEvents(pool: HikariDataSource, url: String, pass: String?, audit: PostgresAuditingManager) {
        fun event(type: AuditEventType) = AuditableEvent(AclKey(UUID.randomUUID()), UUID.randomUUID(),
            Principal(PrincipalType.USER, "fixture"), type, data = mapOf("label" to "Café"))
        val denial = event(AuditEventType.ACCESS_DENIED)
        val success = event(AuditEventType.UPDATE_STUDY)
        assertEquals(1, audit.recordEvents(listOf(denial)))
        assertEquals(0, audit.recordEvents(listOf(denial)))
        pool.connection.use { connection ->
            connection.autoCommit = false
            PinnedPlatformConnection.committing(pool, connection) {
                audit.recordEvents(connection, listOf(success))
            }
        }
        DriverManager.getConnection(url, "fresh_owner", pass).use { db ->
            db.prepareStatement("""
                SELECT count(*) FROM public.audit WHERE event_id IN (?, ?)
                  AND details->>'label' = 'Café' AND occurred_at IS NOT NULL
            """).use { query ->
                query.setObject(1, denial.eventId)
                query.setObject(2, success.eventId)
                query.executeQuery().use { rows -> assertTrue(rows.next()); assertEquals(2, rows.getInt(1)) }
            }
            checkDownloads(AuditService(audit), db)
        }
    }

    private fun checkSessionState(resolver: StorageResolver) {
        val maps = mock<HazelcastInstance>()
        val map = mock<IMap<String, Long>>()
        whenever(maps.getMap<String, Long>(any())).thenReturn(map)
        whenever(map.name).thenReturn("JWT_BLOCKLIST")
        val state = JwtBlocklist(maps, resolver)
        val id = UUID.randomUUID().toString()
        repeat(2) { assertTrue(state.blockToken(id, Instant.now().plusSeconds(600))) }
        assertTrue(state.isBlocked(id))
    }

    @RestController
    class DownloadFixture(private val service: AuditService, val study: UUID, val mode: String) {
        @GetMapping("/download", produces = ["text/csv"])
        fun export(): PostgresDownloadWrapper {
            service.auditDownload {
                studyId(study)
                resourceType("Fixture")
                phiFields(listOf("participantId"))
            }
            val cursor = mock<ResultSet>()
            whenever(cursor.next()).thenReturn(true, true, false)
            var n = 0
            return PostgresDownloadWrapper(BasePostgresIterable(
                Supplier { StatementHolder(mock(), mock(), cursor) },
            ) {
                n++
                check(mode != "cursor" || n != 2) { "second row failed" }
                mapOf<String, Any>("value" to n)
            }).withColumnAdvice(listOf("value"))
        }
    }

    private fun checkDownloads(audit: AuditService, db: Connection) {
        for (mode in listOf("ok", "cursor", "abort")) {
            val study = UUID.randomUUID()
            val interrupted = Filter { request, response, chain ->
                chain.doFilter(request, object : HttpServletResponseWrapper(response as HttpServletResponse) {
                    override fun flushBuffer() {
                        super.flushBuffer()
                        if (mode == "abort") throw IOException("client went away")
                    }
                })
            }
            val mvc = MockMvcBuilders.standaloneSetup(DownloadFixture(audit, study, mode))
                .addInterceptors(DownloadAuditInterceptor)
                .setHandlerExceptionResolvers({ _, _, _, ex -> if (ex is IOException) ModelAndView() else null })
                .addFilters<org.springframework.test.web.servlet.setup.StandaloneMockMvcBuilder>(interrupted)
                .setMessageConverters(PostgresDownloadCsvHttpMessageConverter()).build()
            val result = runCatching { mvc.perform(get("/download")).andReturn().response }
            if (mode == "ok") assertEquals(listOf("value", "1", "2"), result.getOrThrow().contentAsString.trim().lines())
            if (mode == "cursor") assertTrue(result.exceptionOrNull()?.stackTraceToString()?.contains("second row failed") == true)
            if (mode == "abort") {
                assertTrue(result.getOrThrow().isCommitted)
                assertEquals(200, result.getOrThrow().status)
            }
            db.prepareStatement("""
                SELECT a.details->>'success', d.details->>'success', d.details->>'accessedPHI',
                       d.details->'phiFields'->>0, count(*) OVER ()
                FROM audit a JOIN audit d ON d.details->>'attemptId' = a.event_id::text
                WHERE a.study_id = ? AND d.study_id = a.study_id AND a.action = 'DOWNLOAD_STARTED'
                  AND d.action = 'DOWNLOAD'
            """).use { statement ->
                statement.setObject(1, study)
                statement.executeQuery().use { rows ->
                    assertTrue(mode, rows.next())
                    assertEquals(null, rows.getString(1))
                    assertEquals(mode, (mode == "ok").toString(), rows.getString(2))
                    assertEquals("true", rows.getString(3))
                    assertEquals("participantId", rows.getString(4))
                    assertEquals(1, rows.getInt(5))
                }
            }
        }
    }
}
