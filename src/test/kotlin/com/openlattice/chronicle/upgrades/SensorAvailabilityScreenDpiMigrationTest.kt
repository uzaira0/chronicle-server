package com.openlattice.chronicle.upgrades

import com.openlattice.chronicle.android.AndroidDeviceSensorAvailability
import com.openlattice.chronicle.android.AndroidSensorType
import com.openlattice.chronicle.contract.ChronicleContractTestSchema
import com.openlattice.chronicle.storage.AndroidSensorAvailabilityRepository
import com.openlattice.chronicle.storage.PostgresColumns
import java.sql.Connection
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.testcontainers.containers.PostgreSQLContainer

/**
 * An install of the published 2026.12.3 release (the availability table without the pixels-per-inch columns, Flyway at
 * V8, one device snapshot stored) upgrades through V10: the columns appear, the stored snapshot keeps its values with
 * empty new columns, and the device's next report stores them.
 */
class SensorAvailabilityScreenDpiMigrationTest {
    private val dpiColumns = listOf(PostgresColumns.SCREEN_XDPI, PostgresColumns.SCREEN_YDPI).map { it.name }
    private val study = UUID.randomUUID()
    private val device = UUID.fromString("44444444-4444-4444-8444-444444444444")

    @Test
    fun aPublishedInstallGainsThePixelsPerInchColumnsAndKeepsItsSnapshot() {
        ChronicleContractTestSchema.legacyPostgresContainer("sensor_availability_dpi_upgrade").use { postgres ->
            postgres.start()
            ChronicleContractTestSchema.waitForQueryReady(postgres)
            installPublishedRelease(postgres)

            val upgrade = ChronicleContractTestSchema.flywayFor(postgres.jdbcUrl, postgres.username, postgres.password).migrate()
            assertTrue(upgrade.success)
            assertEquals(shippedMigrationsAfter(PUBLISHED_VERSION), upgrade.migrationsExecuted)

            postgres.createConnection("").use(::assertSnapshotKeptAndNextReportStored)
        }
    }

    /** The availability table as 2026.12.3 shipped it, Flyway at V8, and one device snapshot stored. */
    private fun installPublishedRelease(postgres: PostgreSQLContainer<*>) {
        postgres.createConnection("").use { connection ->
            ChronicleContractTestSchema.applyFrameworkBootstrap(connection)
            connection.createStatement().use { statement ->
                dpiColumns.forEach { statement.execute("ALTER TABLE android_device_sensor_availability DROP COLUMN $it") }
            }
        }
        FlywayMigrationService.baseConfiguration().target(PUBLISHED_VERSION.toString())
            .dataSource(postgres.jdbcUrl, postgres.username, postgres.password).load().migrate()
        postgres.createConnection("").use { connection ->
            assertEquals(emptyList<String>(), columns(connection).filter { it in dpiColumns })
            insertPublishedSnapshot(connection)
        }
    }

    private fun assertSnapshotKeptAndNextReportStored(connection: Connection) {
        assertEquals(dpiColumns, columns(connection).filter { it in dpiColumns })
        val repository = AndroidSensorAvailabilityRepository(connection)
        val kept = repository.listForStudy(study).single()
        assertEquals(1080, kept.screenWidthPixels)
        assertEquals(2400, kept.screenHeightPixels)
        assertEquals(420, kept.screenDensityDpi)
        assertEquals(1, kept.displayRotation)
        assertNull(kept.screenXdpi)
        assertNull(kept.screenYdpi)

        repository.upsert(study, PARTICIPANT, device, AndroidDeviceSensorAvailability(
            availableSensors = kept.availableSensors,
            screenWidthPixels = kept.screenWidthPixels,
            screenHeightPixels = kept.screenHeightPixels,
            screenDensityDpi = kept.screenDensityDpi,
            displayRotation = kept.displayRotation,
            screenXdpi = 409.432f,
            screenYdpi = 411.891f,
        ))
        val next = repository.listForStudy(study).single()
        assertEquals(409.432f, next.screenXdpi)
        assertEquals(411.891f, next.screenYdpi)
        assertEquals(2400, next.screenHeightPixels)
    }

    private fun insertPublishedSnapshot(connection: Connection) = connection.prepareStatement(
        """
        INSERT INTO android_device_sensor_availability (study_id, participant_id, random_device_id, available_sensors,
            screen_width_pixels, screen_height_pixels, screen_density_dpi, display_rotation, reported_at)
        VALUES (?, ?, ?::uuid, ARRAY['${AndroidSensorType.accelerometer.name}'], 1080, 2400, 420, 1, now())
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, study)
        statement.setString(2, PARTICIPANT)
        statement.setString(3, device.toString())
        statement.executeUpdate()
    }

    private fun columns(connection: Connection): List<String> = connection.prepareStatement(
        "SELECT column_name FROM information_schema.columns WHERE table_schema = 'public' " +
            "AND table_name = 'android_device_sensor_availability' ORDER BY ordinal_position",
    ).use { statement ->
        statement.executeQuery().use { rows -> generateSequence { if (rows.next()) rows.getString(1) else null }.toList() }
    }

    private companion object {
        /** 2026.12.3 published the last V8 migration. */
        const val PUBLISHED_VERSION = 8
        const val PARTICIPANT = "participant-1"
    }
}
