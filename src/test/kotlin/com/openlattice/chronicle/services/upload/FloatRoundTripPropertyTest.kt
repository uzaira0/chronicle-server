package com.openlattice.chronicle.services.upload

import com.fasterxml.jackson.core.type.TypeReference
import com.openlattice.chronicle.android.AndroidDeviceSensorAvailability
import com.openlattice.chronicle.android.AndroidSensorSample
import com.openlattice.chronicle.android.AndroidSensorType
import com.openlattice.chronicle.collection.AndroidDeviceSettingsEvent
import com.openlattice.chronicle.collection.AndroidHealthMetricEvent
import com.openlattice.chronicle.collection.AndroidInteractionEvent
import com.openlattice.chronicle.collection.BatteryChargingState
import com.openlattice.chronicle.collection.BatteryHealth
import com.openlattice.chronicle.collection.BatteryPlugType
import com.openlattice.chronicle.collection.BatterySample
import com.openlattice.chronicle.collection.HealthConnectRecordType
import com.openlattice.chronicle.collection.HealthMetricType
import com.openlattice.chronicle.collection.InteractionEventType
import com.openlattice.chronicle.configuration.JacksonSecurityConfig
import com.openlattice.chronicle.services.delete.ServerSweepTestFixture
import com.openlattice.chronicle.services.studies.AuthorizedHealthScope
import com.openlattice.chronicle.storage.AndroidSensorAvailabilityRepository
import com.openlattice.chronicle.storage.ChroniclePostgresTables
import com.openlattice.chronicle.storage.rls.RLSFixtureContext
import com.zaxxer.hikari.HikariDataSource
import io.kotest.property.Arb
import io.kotest.property.arbitrary.enum
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.numericFloat
import io.kotest.property.checkAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.time.Instant
import java.time.OffsetDateTime
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * Values at the edges of the float range survive every upload that stores floating point. The exact receipts (sensor,
 * battery) read the stored rows back and compare them with the upload; the compare added in aee0497f was tested only
 * with ordinary values and refused -0.0, which PostgreSQL JSONB keeps as 0. Each batch here goes through the HTTP
 * mapper, is accepted, its identical retry is accepted as a duplicate, and the stored values equal the sent ones
 * numerically.
 */
class FloatRoundTripPropertyTest : ServerSweepTestFixture() {
    @get:Rule val fixtureContext = RLSFixtureContext()

    private companion object {
        /** Signed zeros, the smallest subnormal, a small and the largest subnormal, and the largest finite value. */
        val FLOATS = listOf(0.0f, -0.0f, Float.MIN_VALUE, -Float.MIN_VALUE, 1.0e-40f, -1.0e-40f,
            Math.nextDown(java.lang.Float.MIN_NORMAL), -Math.nextDown(java.lang.Float.MIN_NORMAL), Float.MAX_VALUE, -Float.MAX_VALUE)
        val DOUBLES = listOf(0.0, -0.0, Double.MIN_VALUE, -Double.MIN_VALUE, 1.0e-310, -1.0e-310,
            Math.nextDown(java.lang.Double.MIN_NORMAL), -Math.nextDown(java.lang.Double.MIN_NORMAL), Double.MAX_VALUE, -Double.MAX_VALUE)

        /** Nanoseconds of the second: PostgreSQL keeps microseconds and JDBC rounds half up, carrying into the next second. */
        val NANOS = listOf(0, 1, 499, 500, 999, 123_456_789, 999_999_499, 999_999_500, 999_999_999)
        const val PROPERTY_RUNS = 100
        const val ZONE = "America/Santiago"
        val FLOAT_LIST = object : TypeReference<List<Float>>() {}

        fun <T> List<T>.at(index: Int): T = this[Math.floorMod(index, size)]
    }

    private val wire = JacksonSecurityConfig().secureObjectMapper()
    private val base = OffsetDateTime.parse("2026-11-30T12:00:00-03:00")

    /** The rows as the server's HTTP mapper reads them from the JSON a phone sends. */
    private inline fun <reified T> overTheWire(rows: List<T>): List<T> {
        val read: List<T> = wire.readValue(wire.writeValueAsString(rows),
            wire.typeFactory.constructCollectionType(List::class.java, T::class.java))
        assertEquals("the JSON wire keeps every value, -0.0 included", rows, read)
        return read
    }

    private fun assertSameNumber(what: String, sent: Number?, stored: Number?) {
        val same = if (sent == null || stored == null) sent == stored else sent.toDouble() == stored.toDouble()
        assertTrue("$what: sent $sent, stored $stored", same)
    }

    private fun sensorSample(type: AndroidSensorType, nanos: Int, shift: Int) = AndroidSensorSample(
        UUID.randomUUID(), type, base.withNano(nanos), ZONE,
        x = FLOATS.at(shift), y = FLOATS.at(shift + 1), z = FLOATS.at(shift + 2), w = FLOATS.at(shift + 3), accuracy = 3,
        values = FLOATS.indices.map { FLOATS.at(shift + it) },
    )

    private class StoredSensorRow(val axes: List<Float?>, val values: List<Float>, val time: Instant)

    private fun storedSensorRows(pool: HikariDataSource, study: UUID): Map<UUID, StoredSensorRow> = pool.connection.use { connection ->
        connection.prepareStatement(
            "SELECT sample_id, x, y, z, w, values, sample_timestamp FROM android_sensor_data WHERE study_id = ?",
        ).use { statement ->
            statement.setObject(1, study)
            statement.executeQuery().use { rows ->
                buildMap {
                    while (rows.next()) put(rows.getObject(1, UUID::class.java), StoredSensorRow(
                        axes = (2..5).map { rows.getObject(it, Float::class.javaObjectType) },
                        values = wire.readValue(rows.getString(6), FLOAT_LIST),
                        time = rows.getObject(7, OffsetDateTime::class.java).toInstant(),
                    ))
                }
            }
        }
    }

    /** The [columns] of each row of [table] in [study], by event ID, as doubles (null for SQL NULL). */
    private fun storedNumbers(pool: HikariDataSource, table: String, study: UUID, columns: List<String>): Map<String, List<Double?>> =
        pool.connection.use { connection ->
            connection.prepareStatement("SELECT event_id, ${columns.joinToString()} FROM $table WHERE study_id = ?").use { statement ->
                statement.setObject(1, study)
                statement.executeQuery().use { rows ->
                    buildMap {
                        while (rows.next()) put(rows.getString(1), columns.indices.map { rows.getObject(it + 2, Double::class.javaObjectType) })
                    }
                }
            }
        }

    private fun assertStoredNumbers(sent: Map<String, List<Number?>>, stored: Map<String, List<Double?>>) {
        assertEquals(sent.keys, stored.keys)
        for ((id, values) in sent) {
            values.zip(stored.getValue(id)).forEach { (value, kept) -> assertSameNumber(id, value, kept) }
        }
    }

    /** Red before the fix: every sample with -0.0 in values was refused as conflicting with itself. */
    @Test fun everySensorTypeConfirmsEdgeFloatsAndNanosecondTimesOnUploadAndRetry() =
        withPlatformStorage("float-sensor-table") { study, participant, storage, pool ->
            val samples = AndroidSensorType.entries.flatMap { type ->
                NANOS.mapIndexed { index, nanos -> sensorSample(type, nanos, index + type.ordinal) }
            }
            val sent = overTheWire(samples)
            val device = UUID.randomUUID()
            val service = AndroidSensorDataUploadService(storage)

            assertEquals(samples.size, service.uploadWithExactReceipt(study, participant, device, sent))
            assertEquals("the identical retry is a duplicate", samples.size,
                service.uploadWithExactReceipt(study, participant, device, sent))

            val stored = storedSensorRows(pool, study)
            assertEquals(sent.map { it.id }.toSet(), stored.keys)
            for (sample in sent) {
                val row = stored.getValue(sample.id)
                listOf(sample.x, sample.y, sample.z, sample.w).zip(row.axes)
                    .forEach { (axis, kept) -> assertSameNumber("${sample.sensor} axes", axis, kept) }
                assertEquals(sample.values.size, row.values.size)
                sample.values.zip(row.values).forEach { (value, kept) -> assertSameNumber("${sample.sensor} values", value, kept) }
                assertEquals(sample.timestamp.toInstant().plusNanos(500).truncatedTo(ChronoUnit.MICROS), row.time)
            }
        }

    @Test fun arbitraryFiniteFloatsAndNanosecondsAreConfirmedOnUploadAndRetry() =
        withPlatformStorage("float-sensor-property") { study, participant, storage, _ ->
            val device = UUID.randomUUID()
            val service = AndroidSensorDataUploadService(storage)
            runBlocking {
                val readings = Arb.list(Arb.numericFloat(), 1..16)
                checkAll(PROPERTY_RUNS, Arb.enum<AndroidSensorType>(), readings, Arb.int(0..999_999_999)) { type, values, nanos ->
                    val sent = overTheWire(listOf(AndroidSensorSample(UUID.randomUUID(), type, base.withNano(nanos), ZONE,
                        x = values[0], y = values.getOrNull(1), z = values.getOrNull(2), w = values.getOrNull(3), values = values)))
                    assertEquals(1, service.uploadWithExactReceipt(study, participant, device, sent))
                    assertEquals(1, service.uploadWithExactReceipt(study, participant, device, sent))
                }
            }
        }

    @Test fun batteryNanosecondTimesAreConfirmedOnUploadAndRetry() =
        withPlatformStorage("float-battery") { study, participant, storage, _ ->
            val device = UUID.randomUUID()
            val service = BatteryTelemetryUploadService(storage)
            fun battery(nanos: Int) = BatterySample(UUID.randomUUID().toString(), base.withNano(nanos), ZONE, 50,
                BatteryChargingState.DISCHARGING, BatteryPlugType.UNPLUGGED, 220, 4000, BatteryHealth.GOOD, producerVersion = "2026.12.02 (95)")
            val table = overTheWire(NANOS.map(::battery))
            assertEquals(table.size, service.uploadWithExactReceipt(study, participant, device, table))
            assertEquals(table.size, service.uploadWithExactReceipt(study, participant, device, table))
            runBlocking {
                checkAll(PROPERTY_RUNS, Arb.int(0..999_999_999)) { nanos ->
                    val sent = overTheWire(listOf(battery(nanos)))
                    assertEquals(1, service.uploadWithExactReceipt(study, participant, device, sent))
                    assertEquals(1, service.uploadWithExactReceipt(study, participant, device, sent))
                }
            }
        }

    @Test fun interactionCoordinatesAndVelocitiesKeepTheirValues() =
        withPlatformStorage("float-interaction") { study, participant, storage, pool ->
            val unit = DOUBLES.filter { it in 0.0..1.0 } + 1.0
            val sent = overTheWire(DOUBLES.indices.map { index ->
                AndroidInteractionEvent(UUID.randomUUID().toString(), base.withNano(NANOS.at(index)), ZONE, InteractionEventType.SCROLL,
                    gridRows = 4, gridCols = 3, gridRow = 1, gridCol = 1, elementRole = "android.widget.ScrollView",
                    foregroundPackage = "com.example.reader", normalizedX = unit.at(index), normalizedY = unit.at(index + 1),
                    scrollVelocityX = DOUBLES.at(index), scrollVelocityY = DOUBLES.at(index + 1))
            })
            val service = InteractionEventsUploadService(storage)
            repeat(2) { assertEquals(sent.size, service.upload(study, participant, sent)) }

            val columns = listOf("normalized_x", "normalized_y", "scroll_velocity_x", "scroll_velocity_y")
            assertStoredNumbers(
                sent.associate { it.id to listOf(it.normalizedX, it.normalizedY, it.scrollVelocityX, it.scrollVelocityY) },
                storedNumbers(pool, ChroniclePostgresTables.INTERACTION_EVENTS.name, study, columns),
            )
        }

    @Test fun deviceFontScalesKeepTheirValues() = withPlatformStorage("float-device-settings") { study, participant, storage, pool ->
        val scales = listOf(Float.MIN_VALUE, 1.0e-40f, Math.nextDown(java.lang.Float.MIN_NORMAL), java.lang.Float.MIN_NORMAL, 1.15f, Float.MAX_VALUE)
        val sent = overTheWire(scales.mapIndexed { index, scale ->
            AndroidDeviceSettingsEvent(UUID.randomUUID().toString(), base.withNano(NANOS.at(index)), ZONE, fontScale = scale)
        })
        val service = DeviceSettingsUploadService(storage)
        repeat(2) { assertEquals(sent.size, service.upload(study, participant, sent)) }

        assertStoredNumbers(sent.associate { it.id to listOf(it.fontScale) },
            storedNumbers(pool, ChroniclePostgresTables.DEVICE_SETTINGS.name, study, listOf("font_scale")))
    }

    @Test fun healthValuesKeepTheirValues() = withPlatformStorage("float-health") { study, participant, storage, pool ->
        val start = base.toInstant().toEpochMilli()
        val sent = overTheWire(DOUBLES.mapIndexed { index, value ->
            AndroidHealthMetricEvent(UUID.randomUUID().toString(), base.withNano(NANOS.at(index)), ZONE, HealthMetricType.STEPS,
                value, "count", start, start + 60_000)
        })
        val service = HealthMetricsUploadService(storage)
        val scope = AuthorizedHealthScope(study, participant, UUID.randomUUID(), HealthConnectRecordType.entries.toSet())
        repeat(2) { assertEquals(sent.size, service.upload(scope, sent)) }

        assertStoredNumbers(sent.associate { it.id to listOf(it.value) },
            storedNumbers(pool, ChroniclePostgresTables.HEALTH_METRICS.name, study, listOf("metric_value")))
    }

    @Test fun screenPixelsPerInchKeepTheirValues() = withPlatformStorage("float-sensor-availability") { study, participant, _, pool ->
        val reports = FLOATS.indices.associate { index ->
            UUID.randomUUID() to overTheWire(listOf(AndroidDeviceSensorAvailability(
                availableSensors = setOf(AndroidSensorType.accelerometer), screenXdpi = FLOATS.at(index), screenYdpi = FLOATS.at(index + 1),
            ))).single()
        }
        pool.connection.use { connection ->
            val repository = AndroidSensorAvailabilityRepository(connection)
            repeat(2) { reports.forEach { (device, report) -> assertEquals(1, repository.upsert(study, participant, device, report)) } }
            assertStoredNumbers(
                reports.entries.associate { (device, report) -> device.toString() to listOf(report.screenXdpi, report.screenYdpi) },
                repository.listForStudy(study).associate { it.randomDeviceId to listOf(it.screenXdpi?.toDouble(), it.screenYdpi?.toDouble()) },
            )
        }
    }
}
