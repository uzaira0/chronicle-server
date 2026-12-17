package com.openlattice.chronicle.storage

import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.sql.Connection
import java.sql.DatabaseMetaData
import java.sql.DriverManager

class StorageLayoutTest {
    @Test fun predecessorKeepsFlyway() {
        val connection = mock<Connection>()
        val metadata = mock<DatabaseMetaData>()
        whenever(connection.metaData).thenReturn(metadata)
        whenever(metadata.databaseMajorVersion).thenReturn(18)
        assertFalse(StorageLayout.isModern(connection))
    }

    /** Run on a blank disposable PG19 database. All catalog mutations roll back. */
    @Test fun distinguishesFreshConvertedAndIncompleteTargets() {
        val port = System.getenv("STORAGE_LAYOUT_TEST_PORT")
        assumeNotNull(port)
        val url = "jdbc:postgresql://127.0.0.1:${port.toInt()}/chronicle_layout_test"
        DriverManager.getConnection(url, "testuser", System.getenv("POSTGRES_PASSWORD")).use { connection ->
            connection.autoCommit = false
            try {
                check(connection.metaData.databaseMajorVersion == 19)
                connection.createStatement().use { sql ->
                    fun refuse() = assertThrows(IllegalStateException::class.java) { StorageLayout.isModern(connection) }
                    refuse()
                    sql.execute("CREATE TABLE public.chronicle_usage_events(id bigint)")
                    refuse()
                    sql.execute("CREATE TABLE public.streams(id bigint)")
                    refuse()
                    sql.execute("CREATE TABLE public.chronicle_storage_history(baseline text PRIMARY KEY)")
                    sql.execute("INSERT INTO public.chronicle_storage_history VALUES ('pg19-1')")
                    refuse()
                    sql.execute("DROP TABLE public.chronicle_usage_events")
                    assertTrue(StorageLayout.isModern(connection))
                    sql.execute("CREATE TABLE public.v17_record_identity(id bigint)")
                    refuse()
                    sql.execute("CREATE SCHEMA chronicle_v17")
                    refuse()
                    sql.execute("INSERT INTO public.chronicle_storage_history VALUES ('v17-converted')")
                    refuse()
                    sql.execute("INSERT INTO public.chronicle_storage_history VALUES ('v17-cutover-approved')")
                    assertTrue(StorageLayout.isModern(connection))
                    sql.execute("ALTER SCHEMA chronicle_v17 RENAME TO missing_archive")
                    refuse()
                }
            } finally {
                connection.rollback()
            }
        }
    }
}
