package com.openlattice.chronicle.ids

import com.geekbeast.postgres.PostgresTableManager
import com.geekbeast.rhizome.mapstores.SelfRegisteringMapStore
import com.google.common.eventbus.EventBus
import com.openlattice.chronicle.ids.mapstores.IdGenerationMapstore
import com.openlattice.chronicle.ids.mapstores.LongIdsMapstore
import com.openlattice.chronicle.mapstores.MapstoresPod
import com.openlattice.chronicle.mapstores.ids.Range
import com.openlattice.chronicle.storage.StorageResolver
import com.zaxxer.hikari.HikariDataSource
import org.jdbi.v3.core.Jdbi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assume.assumeNotNull
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import java.sql.Statement

class IdMapstoreLayoutTest {
    /** Run once on empty PG18 for legacy registration and once on empty PG19 for cutover. */
    @Test fun legacyRangesSurviveAndModernStartsWithoutIdTables() {
        val port = System.getenv("STORAGE_ID_TEST_PORT")
        assumeNotNull(port)
        HikariDataSource().use { pool ->
            pool.jdbcUrl = "jdbc:postgresql://127.0.0.1:${port.toInt()}/chronicle_id_test"
            pool.username = "testuser"
            pool.password = System.getenv("POSTGRES_PASSWORD")
            val resolver = mock<StorageResolver>()
            whenever(resolver.getPlatformStorage()).thenReturn(pool)
            pool.connection.use { db ->
                val major = db.metaData.databaseMajorVersion
                check(major == 18 || major == 19)
                db.createStatement().use { sql -> exerciseLayouts(sql, resolver, major) }
            }
        }
    }

    private fun registered(resolver: StorageResolver) = AnnotationConfigApplicationContext().use { context ->
        context.beanFactory.registerSingleton("resolver", resolver)
        context.beanFactory.registerSingleton("eventBus", EventBus())
        context.beanFactory.registerSingleton("ptMgr", mock<PostgresTableManager>())
        context.beanFactory.registerSingleton("jdbi", mock<Jdbi>())
        context.register(MapstoresPod::class.java)
        context.refresh()
        context.getBeansOfType(SelfRegisteringMapStore::class.java).values
            .map { it.mapConfig.name }.filter { it == "LONG_IDS" || it == "ID_GENERATION" }.toSet()
    }

    private fun exerciseLayouts(sql: Statement, resolver: StorageResolver, major: Int) {
        sql.execute("CREATE ROLE chronicle_app NOLOGIN")
        sql.execute("CREATE TABLE chronicle_usage_events(id bigint)")
        sql.execute("CREATE TABLE id_gen(partition_index bigint PRIMARY KEY, msb bigint, lsb bigint)")
        sql.execute("CREATE TABLE base_long_ids(scope text PRIMARY KEY, base bigint)")
        sql.execute("GRANT SELECT, INSERT, UPDATE ON id_gen, base_long_ids TO chronicle_app")
        val pod = MapstoresPod(resolver)
        val (ranges, bases) = if (major == 18) {
            assertEquals(setOf("LONG_IDS", "ID_GENERATION"), registered(resolver))
            checkNotNull(pod.idGenerationMapstore()) to checkNotNull(pod.longIdsMapstore())
        } else {
            // A legacy-only catalog is invalid on PG19. Seed the predecessor rows without registering its stores.
            val incomplete = assertThrows(IllegalStateException::class.java) { pod.idGenerationMapstore() }
            assertEquals("Incomplete Chronicle storage layout", incomplete.message)
            IdGenerationMapstore(resolver.getPlatformStorage()) to LongIdsMapstore(resolver.getPlatformStorage())
        }
        val range = Range(7L shl 48, 2, 19)
        ranges.store(7, range)
        bases.store("scope", 13)
        assertEquals(range, ranges.load(7))
        assertEquals(13L, bases.load("scope"))
        if (major == 18) return

        sql.execute("ALTER TABLE chronicle_usage_events RENAME TO legacy_usage")
        sql.execute("ALTER TABLE id_gen RENAME TO legacy_ranges")
        sql.execute("ALTER TABLE base_long_ids RENAME TO legacy_bases")
        assertThrows(IllegalStateException::class.java) { pod.idGenerationMapstore() }
        sql.execute("CREATE TABLE streams(id bigint)")
        sql.execute("CREATE TABLE chronicle_storage_history(baseline text PRIMARY KEY)")
        sql.execute("INSERT INTO chronicle_storage_history VALUES ('pg19-1')")
        sql.execute("GRANT SELECT (baseline) ON chronicle_storage_history TO chronicle_app")
        repeat(2) { assertEquals(emptySet<String>(), registered(resolver)) }
        sql.execute("CREATE SCHEMA chronicle_v17")
        sql.execute("CREATE TABLE v17_record_identity(id bigint)")
        sql.execute("INSERT INTO chronicle_storage_history VALUES ('v17-converted')")
        assertThrows(IllegalStateException::class.java) { pod.longIdsMapstore() }
        sql.execute("INSERT INTO chronicle_storage_history VALUES ('v17-cutover-approved')")
        assertEquals(emptySet<String>(), registered(resolver))
        sql.executeQuery("SELECT msb, lsb, base FROM legacy_ranges CROSS JOIN legacy_bases").use {
            check(it.next() && it.getLong(1) == 2L && it.getLong(2) == 19L && it.getLong(3) == 13L)
        }
    }
}
