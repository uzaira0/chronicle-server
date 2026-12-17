package com.openlattice.chronicle.ids

import com.geekbeast.postgres.PostgresTableManager
import com.geekbeast.rhizome.mapstores.SelfRegisteringMapStore
import com.google.common.eventbus.EventBus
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

class IdMapstoreLayoutTest {
    /** Empty disposable PG19 database only. Recreate the Spring context on each layout change. */
    @Test fun legacyRangesSurviveAndModernStartsWithoutIdTables() {
        val port = System.getenv("STORAGE_ID_TEST_PORT")
        assumeNotNull(port)
        HikariDataSource().use { pool ->
            pool.jdbcUrl = "jdbc:postgresql://127.0.0.1:${port.toInt()}/chronicle_id_test"
            pool.username = "testuser"
            pool.password = System.getenv("POSTGRES_PASSWORD")
            val resolver = mock<StorageResolver>()
            whenever(resolver.getPlatformStorage()).thenReturn(pool)
            fun registered() = AnnotationConfigApplicationContext().use { context ->
                context.beanFactory.registerSingleton("resolver", resolver)
                context.beanFactory.registerSingleton("eventBus", EventBus())
                context.beanFactory.registerSingleton("ptMgr", mock<PostgresTableManager>())
                context.beanFactory.registerSingleton("jdbi", mock<Jdbi>())
                context.register(MapstoresPod::class.java)
                context.refresh()
                context.getBeansOfType(SelfRegisteringMapStore::class.java).values
                    .map { it.mapConfig.name }.filter { it == "LONG_IDS" || it == "ID_GENERATION" }.toSet()
            }
            pool.connection.use { db ->
                check(db.metaData.databaseMajorVersion == 19)
                db.createStatement().use { sql ->
                    sql.execute("CREATE ROLE chronicle_app NOLOGIN")
                    sql.execute("CREATE TABLE chronicle_usage_events(id bigint)")
                    sql.execute("CREATE TABLE id_gen(partition_index bigint PRIMARY KEY, msb bigint, lsb bigint)")
                    sql.execute("CREATE TABLE base_long_ids(scope text PRIMARY KEY, base bigint)")
                    sql.execute("GRANT SELECT, INSERT, UPDATE ON id_gen, base_long_ids TO chronicle_app")
                    assertEquals(setOf("LONG_IDS", "ID_GENERATION"), registered())
                    val pod = MapstoresPod(resolver)
                    val range = Range(7L shl 48, 2, 19)
                    checkNotNull(pod.idGenerationMapstore()).store(7, range)
                    checkNotNull(pod.longIdsMapstore()).store("scope", 13)
                    assertEquals(range, checkNotNull(pod.idGenerationMapstore()).load(7))
                    assertEquals(13L, checkNotNull(pod.longIdsMapstore()).load("scope"))

                    sql.execute("ALTER TABLE chronicle_usage_events RENAME TO legacy_usage")
                    sql.execute("ALTER TABLE id_gen RENAME TO legacy_ranges")
                    sql.execute("ALTER TABLE base_long_ids RENAME TO legacy_bases")
                    assertThrows(IllegalStateException::class.java) { pod.idGenerationMapstore() }
                    sql.execute("CREATE TABLE streams(id bigint)")
                    sql.execute("CREATE TABLE chronicle_storage_history(baseline text PRIMARY KEY)")
                    sql.execute("INSERT INTO chronicle_storage_history VALUES ('pg19-1')")
                    sql.execute("GRANT SELECT (baseline) ON chronicle_storage_history TO chronicle_app")
                    repeat(2) { assertEquals(emptySet<String>(), registered()) }
                    sql.execute("CREATE SCHEMA chronicle_v17")
                    sql.execute("CREATE TABLE v17_record_identity(id bigint)")
                    sql.execute("INSERT INTO chronicle_storage_history VALUES ('v17-converted')")
                    assertThrows(IllegalStateException::class.java) { pod.longIdsMapstore() }
                    sql.execute("INSERT INTO chronicle_storage_history VALUES ('v17-cutover-approved')")
                    assertEquals(emptySet<String>(), registered())
                    sql.executeQuery("SELECT msb, lsb, base FROM legacy_ranges CROSS JOIN legacy_bases").use {
                        check(it.next() && it.getLong(1) == 2L && it.getLong(2) == 19L && it.getLong(3) == 13L)
                    }
                }
            }
        }
    }
}
