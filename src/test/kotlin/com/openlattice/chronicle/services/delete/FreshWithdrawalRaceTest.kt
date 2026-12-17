package com.openlattice.chronicle.services.delete

import com.openlattice.chronicle.data.ParticipationStatus
import com.openlattice.chronicle.services.studies.ParticipantWithdrawnException
import com.openlattice.chronicle.storage.StorageResolver
import com.zaxxer.hikari.HikariDataSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assume.assumeNotNull
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.springframework.web.server.ResponseStatusException
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Use the real participant lock and application role in run-fresh.sh. */
class FreshWithdrawalRaceTest {
    @Test fun withdrawalWinsAgainstResearcherAndBlocksReenrollment() {
        val port = System.getenv("STORAGE_FRESH_PORT")
        assumeNotNull(port)
        val url = "jdbc:postgresql://127.0.0.1:${port.toInt()}/chronicle_fresh"
        val password = System.getenv("POSTGRES_PASSWORD")
        val study = UUID.randomUUID()
        HikariDataSource().use { app ->
            app.jdbcUrl = url
            app.username = "fresh_owner"
            app.password = password
            app.maximumPoolSize = 1
            app.connectionInitSql = "SET ROLE chronicle_app; SET app.authorized_studies = '$study'; SET app.is_admin = false; SET lock_timeout = '25s'"
            val writer = app.connection.use { conn ->
                conn.createStatement().use { statement ->
                    statement.executeQuery("SELECT pg_backend_pid()").use { check(it.next()); it.getInt(1) }
                }
            }
            val storage = mock<StorageResolver>()
            whenever(storage.getPlatformStorage()).thenReturn(app)
            val service = fixtureStudyService(storage, mock())
            DriverManager.getConnection(url, "fresh_owner", password).use { phone ->
                phone.createStatement().use { sql ->
                    sql.execute("""
                        INSERT INTO studies (study_id,title) VALUES ('$study','Withdrawal race');
                        WITH c AS (INSERT INTO candidates(candidate_id) VALUES (gen_random_uuid()) RETURNING candidate_id)
                        INSERT INTO study_participants(study_id,participant_id,candidate_id,participation_status)
                        SELECT '$study','fixture',candidate_id,'ENROLLED' FROM c;
                    """)
                    phone.autoCommit = false
                    sql.execute("""
                        SELECT * FROM study_participants WHERE study_id='$study' FOR UPDATE;
                        INSERT INTO mobile_withdrawal_requests
                            (request_id,api_key_id,study_id,participant_id,random_device_id,is_already_withdrawn)
                        VALUES (gen_random_uuid(),gen_random_uuid(),'$study','fixture',gen_random_uuid(),false);
                        UPDATE study_participants SET participation_status='NOT_ENROLLED' WHERE study_id='$study';
                    """)
                    Executors.newSingleThreadExecutor().use { executor ->
                        val stale = executor.submit<Int> {
                            assertThrows(ResponseStatusException::class.java) {
                                service.updateParticipationStatus(study, "fixture", ParticipationStatus.PAUSED, 0)
                            }.statusCode.value()
                        }
                        try {
                            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
                            while (!sql.executeQuery("""
                                SELECT pg_backend_pid() = ANY(pg_blocking_pids($writer))
                            """).use { it.next() && it.getBoolean(1) }) {
                                if (stale.isDone) error("Writer did not wait for the participant lock: ${stale.get()}")
                                check(System.nanoTime() < deadline)
                                Thread.sleep(20)
                            }
                            phone.commit()
                        } finally {
                            phone.rollback()
                        }
                        assertEquals(412, stale.get(20, TimeUnit.SECONDS))
                    }
                    val refused = assertThrows(ParticipantWithdrawnException::class.java) {
                        service.updateParticipationStatus(study, "fixture", ParticipationStatus.ENROLLED, 1)
                    }
                    assertEquals(409, refused.statusCode.value())
                    sql.executeQuery("SELECT participation_status,status_revision FROM study_participants WHERE study_id='$study'").use {
                        check(it.next())
                        assertEquals("NOT_ENROLLED", it.getString(1))
                        assertEquals(1L, it.getLong(2))
                    }
                }
            }
        }
    }
}
