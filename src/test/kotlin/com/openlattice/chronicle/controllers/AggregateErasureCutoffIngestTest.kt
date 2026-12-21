package com.openlattice.chronicle.controllers

import com.openlattice.chronicle.collection.AndroidSourceSetting
import com.openlattice.chronicle.collection.AndroidFlavour
import com.openlattice.chronicle.collection.AndroidCollectionAcknowledgment
import com.openlattice.chronicle.collection.IosCollectionSection
import com.openlattice.chronicle.collection.IosBuild
import com.openlattice.chronicle.collection.IosCollectionAcknowledgment
import com.openlattice.chronicle.collection.IosCollectionSource
import com.openlattice.chronicle.collection.IosSourceSetting
import com.openlattice.chronicle.collection.AndroidCollectionSection
import com.openlattice.chronicle.collection.CollectionSettings
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.codahale.metrics.MetricRegistry
import com.codahale.metrics.health.HealthCheckRegistry
import com.geekbeast.jdbc.DataSourceManager
import com.hazelcast.core.HazelcastInstance
import com.openlattice.chronicle.android.AndroidSensorSample
import com.openlattice.chronicle.android.AndroidSensorType
import com.openlattice.chronicle.android.ChronicleSample
import com.openlattice.chronicle.android.ChronicleUsageEvent
import com.openlattice.chronicle.android.UploadReceipt
import com.openlattice.chronicle.android.fromInteractionType
import com.openlattice.chronicle.authorization.AuthorizationManager
import com.openlattice.chronicle.collection.AndroidAppNetworkUsageEvent
import com.openlattice.chronicle.collection.AndroidHealthMetricEvent
import com.openlattice.chronicle.collection.AndroidSleepEvent
import com.openlattice.chronicle.collection.AndroidUploadDiagnosticEvent
import com.openlattice.chronicle.collection.BatteryChargingState
import com.openlattice.chronicle.collection.BatteryHealth
import com.openlattice.chronicle.collection.BatteryPlugType
import com.openlattice.chronicle.collection.BatterySample
import com.openlattice.chronicle.collection.CollectionUploadEvidence
import com.openlattice.chronicle.collection.HealthConnectRecordType
import com.openlattice.chronicle.collection.HealthMetricType
import com.openlattice.chronicle.collection.NetworkUsageType
import com.openlattice.chronicle.collection.SleepEventType
import com.openlattice.chronicle.configuration.ChronicleStorageConfiguration
import com.openlattice.chronicle.configuration.ErrorSanitizationConfig
import com.openlattice.chronicle.configuration.JacksonSecurityConfig
import com.openlattice.chronicle.configuration.MobileApiRequestFilter.Companion.RANDOM_DEVICE_ID_HEADER
import com.openlattice.chronicle.contract.ChronicleContractTestSchema
import com.openlattice.chronicle.data.ParticipationStatus
import com.openlattice.chronicle.generated.UploadLimits
import com.openlattice.chronicle.hazelcast.HazelcastMap
import com.openlattice.chronicle.services.delete.DataDeletionMode
import com.openlattice.chronicle.services.delete.DataDeletionOrchestrator
import com.openlattice.chronicle.services.delete.ServerSweepTestFixture
import com.openlattice.chronicle.services.enrollment.EnrollmentManager
import com.openlattice.chronicle.services.studies.ParticipantCollectionAcknowledgmentService
import com.openlattice.chronicle.services.studies.seedCollectionDecision
import com.openlattice.chronicle.services.upload.AndroidSensorDataUploadService
import com.openlattice.chronicle.services.upload.AppDataUploadService
import com.openlattice.chronicle.services.upload.AppNetworkUsageUploadService
import com.openlattice.chronicle.services.upload.ActivityRecognitionEventsUploadService
import com.openlattice.chronicle.services.upload.AppAudioActivityUploadService
import com.openlattice.chronicle.services.upload.AppAudioContentUploadService
import com.openlattice.chronicle.services.upload.BatteryTelemetryUploadService
import com.openlattice.chronicle.services.upload.ConnectivityStateEventsUploadService
import com.openlattice.chronicle.services.upload.DeviceSettingsUploadService
import com.openlattice.chronicle.services.upload.HealthMetricsUploadService
import com.openlattice.chronicle.services.upload.InteractionEventsUploadService
import com.openlattice.chronicle.services.upload.NotificationActivityUploadService
import com.openlattice.chronicle.services.upload.SleepEventsUploadService
import com.openlattice.chronicle.services.upload.UploadDiagnosticsUploadService
import com.openlattice.chronicle.services.webhooks.WebhookService
import com.openlattice.chronicle.storage.IosSourceTables
import com.openlattice.chronicle.storage.StorageResolver
import com.openlattice.chronicle.storage.rls.RLSConnectionContext
import com.openlattice.chronicle.storage.rls.RLSRequestContext
import com.openlattice.chronicle.study.Study
import com.openlattice.chronicle.study.StudyApi
import com.openlattice.chronicle.study.StudyFeature
import com.openlattice.chronicle.study.StudySettingType
import com.openlattice.chronicle.study.StudySettings
import com.openlattice.chronicle.util.RandomDeviceIdUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.http.MediaType
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import java.time.OffsetDateTime
import java.util.UUID

class AggregateErasureCutoffIngestTest : ServerSweepTestFixture() {
    private val mapper = JacksonSecurityConfig().secureObjectMapper()
    private val participant = "aggregate-subject"
    private val sourceDevice = "aggregate-device"

    @Test fun aPurgeRemovesStoredAggregatesThatStartBeforeItsCutoff() = withEnrolledDevice { study, storage, upload ->
        val observations = observations()
        for ((path, _, rows) in observations) assertEquals(200, upload(path, rows).status)
        eraseCollectedData(study, storage)

        val stored = observations.associate { (_, table, _) -> table to eventIds(study, table) }
        assertEquals(stored.mapValues { setOf("fresh") }, stored)
    }

    @Test fun anExistingGrantReceivesARecoverableRefusalWithoutLosingFreshRows() = withEnrolledDevice { study, storage, upload ->
        val observations = observations()
        eraseCollectedData(study, storage)
        val mixedResponses = observations.associate { (path, _, rows) -> path to upload(path, rows) }
        val codes = mixedResponses.mapValues { it.value.status }
        assertEquals(codes.mapValues { 400 }, codes)
        for ((path, table, rows) in observations) {
            val mixed = mixedResponses.getValue(path)
            val error = mapper.readTree(mixed.contentAsString)
            assertEquals(UploadLimits.UPLOAD_ROW_REJECTED_CODE, error["code"].asText())
            assertFalse(error.has("details"))
            assertEquals(emptySet<String>(), eventIds(study, table))

            for (row in rows.take(2)) {
                val refused = upload(path, listOf(row))
                assertEquals(400, refused.status)
                val detail = mapper.readTree(refused.contentAsString)
                assertEquals(UploadLimits.UPLOAD_ROW_REJECTED_CODE, detail["code"].asText())
                assertFalse(detail.has("details"))
            }
            repeat(2) {
                val accepted = upload(path, listOf(rows.last()))
                assertEquals(200, accepted.status)
                assertEquals("1", accepted.contentAsString)
            }
            assertEquals(setOf("fresh"), eventIds(study, table))
        }
        val freshSleep = observations.single { it.first == StudyApi.SLEEP_PATH }.third.last() as AndroidSleepEvent
        val missingStart = upload(StudyApi.SLEEP_PATH, listOf(freshSleep.copy(id = "unknown-start", segmentStartMillis = null)))
        assertEquals(400, missingStart.status)
        assertFalse(mapper.readTree(missingStart.contentAsString).has("details"))
        val classify = freshSleep.copy(id = "point", eventType = SleepEventType.CLASSIFY, segmentStartMillis = null, segmentEndMillis = null)
        assertEquals(200, upload(StudyApi.SLEEP_PATH, listOf(classify)).status)
        assertEquals(setOf("fresh", "point"), eventIds(study, "sleep_events"))
    }

    @Test fun aForwardDatabaseClockCutoffCannotConfirmErasureOfContemporaryCaptures() = withEnrolledDevice { study, storage, upload ->
        eraseCollectedData(study, storage)
        postgres.createConnection("").use { connection ->
            connection.prepareStatement("UPDATE participant_purge_cutoffs SET cutoff = now() + interval '200 days' WHERE study_id = ?").use {
                it.setObject(1, study)
                assertEquals(1, it.executeUpdate())
            }
        }
        for ((path, table, rows) in observations()) {
            val response = upload(path, listOf(rows.last()))
            assertEquals(400, response.status)
            val error = mapper.readTree(response.contentAsString)
            assertEquals(UploadLimits.UPLOAD_ROW_REJECTED_CODE, error["code"].asText())
            assertFalse("The phone must keep a recoverable original when capture order is uncertain", error.has("details"))
            assertEquals(emptySet<String>(), eventIds(study, table))
        }
    }

    /** An iPhone uploads only through its own sources' routes: the Android-shaped iOS routes are gone and store nothing. */
    @Test fun theRetiredAndroidShapedIosRoutesAreNotServed() = withEnrolledDevice { study, _, upload ->
        val (_, healthTable, rows) = observations().single { it.first == StudyApi.HEALTH_CONNECT_PATH }
        val connectivity = pointRoutes().single { it.module == AndroidCollectionSource.CONNECTIVITY }
        for ((path, table, body) in listOf(
            Triple(StudyApi.IOS_PATH + StudyApi.HEALTH_CONNECT_PATH, healthTable, rows),
            Triple(StudyApi.IOS_PATH + connectivity.path, connectivity.table, listOf<Any>(connectivity.payload("fresh", OffsetDateTime.now()))),
        )) {
            assertEquals(path, 404, upload(path, body).status)
            assertEquals(emptySet<String>(), eventIds(study, table))
        }
    }

    @Test fun countOnlyPointRoutesNeverAcknowledgeARowTheCutoffFiltered() = assertCountedPointRoutes(pointRoutes())

    /**
     * Each iOS source's own route judges its rows by the erasure cutoff: a batch with a row observed before it is refused
     * recoverably and stores nothing, and a row observed after it is stored once however often it is resent.
     */
    @Test fun iosSourceRoutesRefuseRowsBeforeTheErasureCutoffWithoutClearingTheirQueue() {
        val sources = IosSourceTables.BY_SOURCE.keys
        withEnrolledDevice(collection = emptySet(), iosCollection = sources) { study, storage, upload ->
            val now = OffsetDateTime.now()
            val old = sources.associateWith { IosSourceRecordFixtures.record(it, now.minusHours(1)) }
            val fresh = sources.associateWith { IosSourceRecordFixtures.record(it, now.plusHours(1)) }
            fun path(source: IosCollectionSource) = requireNotNull(source.uploadPath).substringAfter("/participant/{participantId}")
            for (source in sources) assertEquals(source.id, 200, upload(path(source), listOf(old.getValue(source))).status)
            eraseCollectedData(study, storage)
            for (source in sources) {
                val table = IosSourceTables.BY_SOURCE.getValue(source).name
                assertRecoverableRefusal(upload(path(source), listOf(old.getValue(source), fresh.getValue(source))))
                assertEquals(source.id, emptySet<String>(), eventIds(study, table, "record_id"))
                assertRecoverableRefusal(upload(path(source), listOf(old.getValue(source))))
                repeat(2) { assertReceipt(upload(path(source), listOf(fresh.getValue(source))), fresh.getValue(source).recordId) }
                assertEquals(source.id, setOf(fresh.getValue(source).recordId.toString()), eventIds(study, table, "record_id"))
            }
        }
    }

    @Test fun androidBatteryRouteHoldsDisputedRowsAndAcknowledgesOnlyProvenIdentities() =
        withEnrolledDevice(setOf(AndroidCollectionSource.BATTERY)) { study, storage, upload ->
            val now = OffsetDateTime.now().withNano(999_999_500)
            val freshId = UUID.randomUUID()
            val fresh = BatterySample(freshId.toString(), now.plusHours(1), "UTC", 80, BatteryChargingState.DISCHARGING,
                BatteryPlugType.UNPLUGGED, 250, 4200, BatteryHealth.GOOD)
            val old = fresh.copy(id = UUID.randomUUID().toString(), timestamp = now.minusHours(1))
            eraseCollectedData(study, storage)
            registerDataWebhook(study)

            assertRecoverableRefusal(upload(StudyApi.BATTERY_PATH, listOf(old, fresh)))
            assertRecoverableRefusal(upload(StudyApi.BATTERY_PATH, listOf(old)))
            assertEquals(emptySet<String>(), eventIds(study, "battery_telemetry", "sample_id"))
            assertTrue(eventIds(study, "participant_stats", "android_last_ping::text").filterNotNull().isEmpty())
            assertEquals(emptyList<Int>(), dataWebhookCounts(study))

            repeat(2) { attempt ->
                val reply = upload(StudyApi.BATTERY_PATH, listOf(fresh))
                assertEquals(reply.contentAsString, 200, reply.status)
                val receipt = mapper.readValue(reply.contentAsString, UploadReceipt::class.java)
                assertEquals(setOf(freshId), receipt.acceptedIds)
                assertEquals(emptySet<UUID>(), receipt.discardedIds)
                assertEquals(setOf(fresh.id), eventIds(study, "battery_telemetry", "sample_id"))
                assertEquals(List(attempt + 1) { 1 }, dataWebhookCounts(study))
            }
            val lastPing = eventIds(study, "participant_stats", "android_last_ping::text").single()
            assertTrue(lastPing != null)
            val conflicting = fresh.copy(levelPercent = 81)
            val otherFresh = fresh.copy(id = UUID.randomUUID().toString())
            assertRecoverableRefusal(upload(StudyApi.BATTERY_PATH, listOf(otherFresh, conflicting)))
            assertRecoverableRefusal(upload(StudyApi.BATTERY_PATH, listOf(conflicting)))
            assertRecoverableRefusal(upload(StudyApi.BATTERY_PATH, listOf(fresh, fresh)))
            assertEquals(setOf(fresh.id), eventIds(study, "battery_telemetry", "sample_id"))
            assertEquals(setOf("80"), eventIds(study, "battery_telemetry", "level_percent::text"))
            assertEquals(setOf(lastPing), eventIds(study, "participant_stats", "android_last_ping::text"))
            assertEquals(listOf(1, 1), dataWebhookCounts(study))
        }

    @Test fun androidUsageAndSensorReceiptsHoldClockDisputesButStillDiscardAnUnauthorizedModule() = withEnrolledDevice(
        setOf(AndroidCollectionSource.USAGE_EVENTS, AndroidCollectionSource.forSensor(AndroidSensorType.accelerometer)),
    ) { study, storage, upload ->
        val now = OffsetDateTime.now()
        val usage = ChronicleUsageEvent("example.app", "Move to Foreground", timestamp = now.plusHours(1),
            timezone = "UTC", applicationLabel = "Fixture", clientEventId = UUID.randomUUID(),
            usageIdentityVersion = 2, uncertainReread = false)
        val oldUsage = usage.copy(clientEventId = UUID.randomUUID(), timestamp = now.minusHours(1))
        val refusedUsage = oldUsage.copy(clientEventId = UUID.randomUUID(), appPackageName = "android",
            interactionType = "Battery Low", eventType = fromInteractionType("Battery Low"))
        val sensor = AndroidSensorSample(UUID.randomUUID(), AndroidSensorType.accelerometer, now.plusHours(1), "UTC", x = 1.0f)
        val oldSensor = sensor.copy(id = UUID.randomUUID(), timestamp = now.minusHours(1))
        val refusedSensor = oldSensor.copy(id = UUID.randomUUID(), sensor = AndroidSensorType.gyroscope)
        eraseCollectedData(study, storage)
        registerDataWebhook(study)

        val sensorReceiptPath = StudyApi.SENSORS_PATH + StudyApi.RECEIPT_PATH
        val mixed = listOf(upload("", listOf(oldUsage, usage)), upload(sensorReceiptPath, listOf(oldSensor, sensor)))
        assertEquals(listOf(400, 400), mixed.map { it.status })
        mixed.forEach(::assertRecoverableRefusal)
        assertEquals(emptySet<String>(), eventIds(study, "upload_buffer", "upload_type"))
        assertEquals(emptySet<String>(), eventIds(study, "android_sensor_data", "sample_id"))
        assertEquals(emptyList<Int>(), dataWebhookCounts(study))
        assertRecoverableRefusal(upload("", listOf(oldUsage)))
        assertRecoverableRefusal(upload(sensorReceiptPath, listOf(oldSensor)))
        repeat(2) {
            assertReceipt(upload("", listOf(refusedUsage, usage)), checkNotNull(usage.clientEventId), checkNotNull(refusedUsage.clientEventId))
            assertReceipt(upload(sensorReceiptPath, listOf(refusedSensor, sensor)), sensor.id, refusedSensor.id)
        }
        assertEquals(listOf(1, 1, 1, 1), dataWebhookCounts(study))
        val conflictingSensor = sensor.copy(x = 2.0f)
        assertRecoverableRefusal(upload(sensorReceiptPath, listOf(sensor.copy(id = UUID.randomUUID()), conflictingSensor)))
        assertRecoverableRefusal(upload(sensorReceiptPath, listOf(conflictingSensor)))
        assertEquals(listOf(1, 1, 1, 1), dataWebhookCounts(study))
        RLSRequestContext.withSystemContext { AppDataUploadService(storage, mock()).drainEventStorage() }
        assertEquals(setOf(usage.clientEventId.toString()), eventIds(study, "chronicle_usage_events", "client_event_id"))
        assertEquals(setOf(sensor.id.toString()), eventIds(study, "android_sensor_data", "sample_id"))
    }

    @Test fun androidDiagnosticsDistinguishClockDisputeFromAnErasedRecord() = withEnrolledDevice(
        setOf(AndroidCollectionSource.UPLOAD_DIAGNOSTICS),
    ) { study, storage, upload ->
        val now = OffsetDateTime.now()
        fun diagnostic(captured: OffsetDateTime) = AndroidUploadDiagnosticEvent(UUID.randomUUID().toString(),
            captured.toLocalDate(), "BATTERY", "TIMEOUT", 1, captured, captured)
        val old = diagnostic(now.minusHours(1))
        val unknowable = diagnostic(now.minusHours(1))
        val fresh = diagnostic(now.plusHours(1))
        val path = StudyApi.UPLOAD_DIAGNOSTICS_PATH
        assertReceipt(upload(path, listOf(old)), UUID.fromString(old.id))
        eraseCollectedData(study, storage)
        assertEquals(emptySet<String>(), eventIds(study, "upload_diagnostics"))

        assertRecoverableRefusal(upload(path, listOf(old, unknowable, fresh)))
        assertRecoverableRefusal(upload(path, listOf(unknowable)))
        assertEquals(emptySet<String>(), eventIds(study, "upload_diagnostics"))
        repeat(2) {
            assertReceipt(upload(path, listOf(old, fresh)), UUID.fromString(fresh.id), UUID.fromString(old.id))
        }
        val retimed = old.copy(day = fresh.day, firstOccurredAt = fresh.firstOccurredAt, lastOccurredAt = fresh.lastOccurredAt)
        assertReceipt(upload(path, listOf(retimed, fresh)), UUID.fromString(fresh.id), UUID.fromString(old.id))
        assertEquals(setOf(fresh.id), eventIds(study, "upload_diagnostics"))

        eraseCollectedData(study, storage, DataDeletionMode.WITHDRAW_AND_ERASE)
        val postWithdrawal = upload(path, listOf(diagnostic(now.plusDays(1))))
        assertEquals(403, postWithdrawal.status)
        assertFalse(mapper.readTree(postWithdrawal.contentAsString).has("discardedIds"))
    }

    private fun assertReceipt(response: MockHttpServletResponse, accepted: UUID, discarded: UUID? = null) {
        assertEquals(response.contentAsString, 200, response.status)
        val receipt = mapper.readValue(response.contentAsString, UploadReceipt::class.java)
        assertEquals(setOf(accepted), receipt.acceptedIds)
        assertEquals(setOfNotNull(discarded), receipt.discardedIds)
    }

    private fun registerDataWebhook(study: UUID) = postgres.createConnection("").use { connection ->
        connection.prepareStatement("""
            INSERT INTO webhook_registrations (study_id, url, secret_hash, event_types, created_by)
            VALUES (?, 'https://example.invalid/fixture-data', 'fixture-hash', ARRAY['DATA_SUBMITTED'], 'fixture')
        """.trimIndent()).use { statement ->
            statement.setObject(1, study)
            assertEquals(1, statement.executeUpdate())
        }
    }

    private fun dataWebhookCounts(study: UUID): List<Int> = postgres.createConnection("").use { connection ->
        connection.prepareStatement("""
            SELECT (payload->'data'->>'recordCount')::integer FROM webhook_deliveries
            WHERE study_id = ? AND event_type = 'DATA_SUBMITTED'
        """.trimIndent()).use { statement ->
            statement.setObject(1, study)
            statement.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getInt(1)) } }
        }
    }

    private fun assertCountedPointRoutes(routes: List<PointRoute>) {
        withEnrolledDevice(routes.mapTo(linkedSetOf()) { it.module }) { study, storage, upload ->
            val now = OffsetDateTime.now()
            val old = routes.associateWith { it.payload("old", now.minusHours(1)) }
            val fresh = routes.associateWith { it.payload("fresh", now.plusHours(1)) }
            for (route in routes) assertEquals(route.path, 200, upload(route.path, listOf(old.getValue(route))).status)
            eraseCollectedData(study, storage)
            val mixed = routes.associateWith { upload(it.path, listOf(old.getValue(it), fresh.getValue(it))) }
            val codes = mixed.mapKeys { it.key.path }.mapValues { it.value.status }
            assertEquals(codes.mapValues { 400 }, codes)
            for ((route, response) in mixed) {
                assertRecoverableRefusal(response)
                assertEquals(emptySet<String>(), eventIds(study, route.table, route.idColumn))
                assertRecoverableRefusal(upload(route.path, listOf(old.getValue(route))))
                repeat(2) {
                    val accepted = upload(route.path, listOf(fresh.getValue(route)))
                    assertEquals(route.path, 200, accepted.status)
                    assertEquals("1", accepted.contentAsString)
                }
                assertEquals(setOf("fresh"), eventIds(study, route.table, route.idColumn))
            }
        }
    }

    private fun assertRecoverableRefusal(response: MockHttpServletResponse) {
        assertEquals(400, response.status)
        val body = mapper.readTree(response.contentAsString)
        assertEquals(UploadLimits.UPLOAD_ROW_REJECTED_CODE, body.path("code").asText())
        assertFalse(body.has("details"))
    }

    private data class PointRoute(
        val module: AndroidCollectionSource, val path: String, val table: String, val fields: Map<String, Any>, val idColumn: String = "event_id",
    ) {
        fun payload(id: String, timestamp: OffsetDateTime): Map<String, Any> =
            fields + mapOf("id" to id, "timestamp" to timestamp.toString(), "timezone" to "UTC")
    }

    private fun pointRoutes(): List<PointRoute> = listOf(
        PointRoute(AndroidCollectionSource.CONNECTIVITY, StudyApi.CONNECTIVITY_STATE_PATH, "connectivity_state_events",
            mapOf("eventType" to "SNAPSHOT", "transport" to "WIFI", "connected" to true)),
        PointRoute(AndroidCollectionSource.DEVICE_SETTINGS, StudyApi.DEVICE_SETTINGS_PATH, "device_settings", mapOf("darkMode" to true)),
        PointRoute(AndroidCollectionSource.ACCESSIBILITY_INTERACTION, StudyApi.INTERACTION_PATH, "interaction_events",
            mapOf("eventType" to "CLICK", "gridRows" to 4, "gridCols" to 4, "gridRow" to 1, "gridCol" to 1,
                "elementRole" to "button", "foregroundPackage" to "example.app")),
        PointRoute(AndroidCollectionSource.AUDIO_ACTIVITY, StudyApi.AUDIO_ACTIVITY_PATH, "app_audio_activity",
            mapOf("eventType" to "SNAPSHOT", "audioActive" to true)),
        PointRoute(AndroidCollectionSource.AUDIO_CONTENT, StudyApi.AUDIO_CONTENT_PATH, "app_audio_content",
            mapOf("audioPackage" to "example.app")),
        PointRoute(AndroidCollectionSource.NOTIFICATION_ACTIVITY, StudyApi.NOTIFICATION_ACTIVITY_PATH, "notification_activity",
            mapOf("eventType" to "POSTED", "packageName" to "example.app")),
        PointRoute(AndroidCollectionSource.ACTIVITY_RECOGNITION, StudyApi.ACTIVITY_RECOGNITION_PATH, "activity_recognition_events",
            mapOf("activityType" to "STILL", "confidence" to 80)),
    )

    private fun observations(): List<Triple<String, String, List<Any>>> {
        val now = OffsetDateTime.now()
        val windows = listOf(
            Triple("old", now.minusMinutes(60), now.minusMinutes(30)),
            Triple("straddling", now.minusMinutes(30), now.plusMinutes(30)),
            Triple("fresh", now.plusMinutes(30), now.plusMinutes(60)),
        )
        return listOf(
            Triple(StudyApi.APP_NETWORK_USAGE_PATH, "app_network_usage", windows.map { (id, start, end) ->
                AndroidAppNetworkUsageEvent(id, now.plusMinutes(65), "UTC", "example.app", NetworkUsageType.WIFI, 1, 2,
                    start.toInstant().toEpochMilli(), end.toInstant().toEpochMilli())
            }),
            Triple(StudyApi.HEALTH_CONNECT_PATH, "health_metrics", windows.map { (id, start, end) ->
                AndroidHealthMetricEvent(id, now.plusMinutes(65), "UTC", HealthMetricType.STEPS, 120.0, "count",
                    start.toInstant().toEpochMilli(), end.toInstant().toEpochMilli())
            }),
            Triple(StudyApi.SLEEP_PATH, "sleep_events", windows.map { (id, start, end) ->
                AndroidSleepEvent(id, end, "UTC", SleepEventType.SEGMENT, start.toInstant().toEpochMilli(), end.toInstant().toEpochMilli())
            }),
        )
    }

    /** An enrolled device that decided on [collection] (an Android phone) or on [iosCollection] (an iPhone). */
    private fun withEnrolledDevice(
        collection: Set<AndroidCollectionSource> = setOf(
            AndroidCollectionSource.APP_NETWORK_USAGE, AndroidCollectionSource.HEALTH_CONNECT, AndroidCollectionSource.SLEEP_SEGMENTS,
        ),
        iosCollection: Set<IosCollectionSource> = emptySet(),
        test: (UUID, StorageResolver, (String, List<Any>) -> MockHttpServletResponse) -> Unit,
    ) {
        val study = UUID.randomUUID()
        seed(study, participant, setOf(StudyFeature.CHRONICLE_DATA_COLLECTION))
        val setting = CollectionSettings(android = AndroidCollectionSection(collection.associateWith { module ->
            val defaults = AndroidSourceSetting.defaultFor(module).withEnabled(true)
            if (module == AndroidCollectionSource.HEALTH_CONNECT) defaults.copy(healthConnectRecordTypes = setOf(HealthConnectRecordType.STEPS))
            else defaults
        }), ios = IosCollectionSection(iosCollection.associateWith { IosSourceSetting.defaultFor(it).withEnabled(true) }),
            settingsVersion = 2)
        postgres.createConnection("").use { connection ->
            connection.prepareStatement("UPDATE studies SET settings = ?::jsonb WHERE study_id = ?").use {
                it.setString(1, mapper.writeValueAsString(StudySettings(mapOf(StudySettingType.DataCollection to setting))))
                it.setObject(2, study)
                assertEquals(1, it.executeUpdate())
            }
            val decision = if (iosCollection.isEmpty()) {
                AndroidCollectionAcknowledgment(flavour = AndroidFlavour.research, collection, OffsetDateTime.now(),
                    settingsVersion = setting.settingsVersion, decisionSeq = 1)
            } else {
                require(collection.isEmpty()) { "A device decides on one platform's sources" }
                IosCollectionAcknowledgment(build = IosBuild.research, iosCollection, OffsetDateTime.now(),
                    settingsVersion = setting.settingsVersion, decisionSeq = 1)
            }
            seedCollectionDecision(connection, study, participant, RandomDeviceIdUtils.deriveRandomDeviceId(study, participant, sourceDevice),
                UUID.randomUUID(), decision)
        }
        val configs = ChronicleContractTestSchema.storageConfigurations(postgres, maximumPoolSize = 4)
        TestSecurityUtils.setupSecurityContext()
        try {
            DataSourceManager(configs, HealthCheckRegistry(), MetricRegistry()).use { sources ->
                val storage = StorageResolver(sources, ChronicleStorageConfiguration())
                AnnotationConfigApplicationContext().use { context ->
                    context.beanFactory.registerSingleton("studyController", controller(storage))
                    context.register(StudyV4Controller::class.java)
                    context.refresh()
                    val mvc = MockMvcBuilders.standaloneSetup(context.getBean(StudyV4Controller::class.java))
                        .setControllerAdvice(ChronicleServerExceptionHandler(mock(), ErrorSanitizationConfig()))
                        .setMessageConverters(MappingJackson2HttpMessageConverter(mapper)).build()
                    test(study, storage) { path, rows ->
                        RLSRequestContext.withContext(RLSConnectionContext("aggregate-fixture", setOf(study), isAdmin = false)) {
                            val platformPath = if (path.startsWith(StudyApi.IOS_PATH + "/")) path else StudyApi.ANDROID_PATH + path
                            mvc.perform(post("${StudyApi.V4_BASE}/$study/participant/$participant$platformPath")
                                .contextPath(StudyApi.SERVICE).header(RANDOM_DEVICE_ID_HEADER, sourceDevice)
                                .header(CollectionUploadEvidence.SETTINGS_VERSION_HEADER, setting.settingsVersion.toString())
                                .header(CollectionUploadEvidence.DECISION_SEQ_HEADER, "1").contentType(MediaType.APPLICATION_JSON)
                                .content(uploadBody(path, rows))).andReturn().response
                        }
                    }
                }
            }
        } finally { TestSecurityUtils.clearSecurityContext() }
    }

    private fun uploadBody(path: String, rows: List<Any>): ByteArray = if (path.isEmpty()) {
        val usageType = mapper.typeFactory.constructCollectionType(List::class.java, ChronicleSample::class.java)
        mapper.writerFor(usageType).writeValueAsBytes(rows)
    } else mapper.writeValueAsBytes(rows)

    private fun eraseCollectedData(study: UUID, storage: StorageResolver, mode: DataDeletionMode = DataDeletionMode.COLLECTED_DATA_PURGE) =
        RLSRequestContext.withSystemContext {
            val erasure = DataDeletionOrchestrator(storage, mock())
            val operation = erasure.quarantineParticipant(study, participant, mode, "fixture-researcher", UUID.randomUUID())
            assertEquals("COMPLETED", erasure.eraseNow(operation, study, "fixture-researcher").status)
        }

    private fun eventIds(study: UUID, table: String, idColumn: String = "event_id"): Set<String?> = postgres.createConnection("").use { connection ->
        connection.prepareStatement("SELECT $idColumn FROM $table WHERE study_id::text = ? AND participant_id = ?").use { query ->
            query.setString(1, study.toString())
            query.setString(2, participant)
            query.executeQuery().use { rows -> buildSet { while (rows.next()) add(rows.getString(1)) } }
        }
    }

    private fun controller(storage: StorageResolver): StudyController {
        val authorization = mock<AuthorizationManager>()
        whenever(authorization.checkIfHasPermissions(any(), any(), any())).thenReturn(true)
        val enrollment = mock<EnrollmentManager>()
        whenever(enrollment.getDeviceParticipationStatus(any(), any())).thenReturn(ParticipationStatus.ENROLLED)
        whenever(enrollment.isKnownDatasource(any(), any(), any())).thenReturn(true)
        val hazelcast = mock<HazelcastInstance>()
        whenever(hazelcast.getMap<UUID, Study>(HazelcastMap.STUDIES.name)).thenReturn(mock())
        return StudyController(
            hazelcastInstance = hazelcast, storageResolver = storage, enrollmentService = mock(), studyService = studyService(storage),
            screenTimeUsageUploadService = mock(), androidSensorDataUploadService = AndroidSensorDataUploadService(storage),
            batteryTelemetryUploadService = BatteryTelemetryUploadService(storage),
            interactionEventsUploadService = InteractionEventsUploadService(storage),
            appAudioActivityUploadService = AppAudioActivityUploadService(storage),
            appAudioContentUploadService = AppAudioContentUploadService(storage),
            notificationActivityUploadService = NotificationActivityUploadService(storage),
            sleepEventsUploadService = SleepEventsUploadService(storage),
            activityRecognitionEventsUploadService = ActivityRecognitionEventsUploadService(storage),
            healthMetricsUploadService = HealthMetricsUploadService(storage),
            connectivityStateEventsUploadService = ConnectivityStateEventsUploadService(storage),
            appNetworkUsageUploadService = AppNetworkUsageUploadService(storage), deviceSettingsUploadService = DeviceSettingsUploadService(storage),
            uploadDiagnosticsUploadService = UploadDiagnosticsUploadService(storage),
            iosSourceUploadServices = com.openlattice.chronicle.services.upload.IosSourceUploadServices(storage),
            appDataUploadService = AppDataUploadService(storage, mock()),
            downloadService = mock(), enrollmentManager = enrollment, authorizationManager = authorization, auditingManager = mock(),
            auditService = mock(), studySettingsAuditService = mock(),
            participantCollectionAcknowledgmentService = ParticipantCollectionAcknowledgmentService(storage),
            studySettingsNotificationService = mock(), apiKeyService = mock(), dataDeletionOrchestrator = mock(), studyLifecycleService = mock(),
            webhookService = WebhookService(storage, mock(), deliveryExecutor = mock()), enrollmentManifestService = mock(),
        )
    }
}
