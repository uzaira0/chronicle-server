package com.openlattice.chronicle.controllers

import com.geekbeast.mappers.mappers.ObjectMappers
import com.openlattice.chronicle.ChronicleServerTests
import com.openlattice.chronicle.android.UploadReceipt
import com.openlattice.chronicle.android.UploadRowRejectionReason
import com.openlattice.chronicle.auditing.AuditingManager
import com.openlattice.chronicle.client.Environment
import com.openlattice.chronicle.client.RetrofitClientFactory
import com.openlattice.chronicle.collection.AndroidCollectionAcknowledgment
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.AndroidFlavour
import com.openlattice.chronicle.collection.CollectionPlatform
import com.openlattice.chronicle.collection.CollectionSettings
import com.openlattice.chronicle.collection.IosBuild
import com.openlattice.chronicle.collection.IosCollectionAcknowledgment
import com.openlattice.chronicle.collection.IosCollectionSection
import com.openlattice.chronicle.collection.IosCollectionSource
import com.openlattice.chronicle.collection.IosScreenState
import com.openlattice.chronicle.collection.IosScreenStateEvent
import com.openlattice.chronicle.collection.IosSourceRecord
import com.openlattice.chronicle.collection.IosSourceSetting
import com.openlattice.chronicle.data.ParticipationStatus
import com.openlattice.chronicle.generated.ChronicleHeaders
import com.openlattice.chronicle.generated.CollectionConsentContracts
import com.openlattice.chronicle.generated.UploadLimits
import com.openlattice.chronicle.participantaccess.ParticipantFormKind
import com.openlattice.chronicle.services.apikeys.ApiKeyService
import com.openlattice.chronicle.services.delete.DataDeletionMode
import com.openlattice.chronicle.services.delete.DataDeletionOrchestrator
import com.openlattice.chronicle.services.participantaccess.ParticipantAccessCodeIssuerType
import com.openlattice.chronicle.services.participantaccess.ParticipantFormAccessService
import com.openlattice.chronicle.sources.IOSDevice
import com.openlattice.chronicle.storage.IosSourceTables
import com.openlattice.chronicle.storage.StorageResolver
import com.openlattice.chronicle.storage.rls.RLSConnectionContext
import com.openlattice.chronicle.storage.rls.RLSRequestContext
import com.openlattice.chronicle.study.EnrollmentPreviewResponse
import com.openlattice.chronicle.study.Study
import com.openlattice.chronicle.study.StudyApi
import com.openlattice.chronicle.study.StudyFeature
import com.openlattice.chronicle.study.StudySettingType
import com.openlattice.chronicle.study.StudyUpdate
import com.openlattice.chronicle.util.API_KEY_HEADER
import com.openlattice.chronicle.util.tests.TestDataFactory
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.OffsetDateTime
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito

/**
 * Each iOS source has one upload route that stores only its own record in its own table, and admits a row only when the
 * participant's iPhone has accepted that one source: refused before any decision, discarded when declined, stored once
 * when accepted (an exact resend is confirmed, a changed resend is a rejected row), and removed by erasure and by
 * withdrawal like every other collection table.
 */
class IosSourceUploadRouteTest : ChronicleServerTests() {
    private val mapper = ObjectMappers.newJsonMapper()
    private val http = HttpClient.newHttpClient()
    private val captured = OffsetDateTime.parse("2026-11-20T08:30:00-03:00")

    private data class Iphone(
        val studyId: UUID,
        val participantId: String,
        val sourceRandomDeviceId: String,
        val apiKey: String,
        val preview: EnrollmentPreviewResponse,
    )

    @Test
    fun anAcknowledgedIphoneCannotWriteAndroidDiagnosticsOrDisplayDimensions() {
        val iphone = enrollIphone(iosStudy("Android-only upload routes"))
        assertEquals(200, acknowledge(iphone, emptySet()).statusCode())
        val android = StudyApi.ANDROID_PATH
        val diagnostic = """[{"id":"${UUID.randomUUID()}","day":"2026-11-20","moduleFamily":"BATTERY",
            "issueCode":"SAMPLE_QUARANTINED","count":1,"firstOccurredAt":"$captured","lastOccurredAt":"$captured"}]"""
        val diagnostics = post(iphone, "$android${StudyApi.UPLOAD_DIAGNOSTICS_PATH}", diagnostic)
        assertEquals(diagnostics.body(), 403, diagnostics.statusCode())
        val availability = post(iphone, "$android/sensors/availability", """{"screenWidthPixels":720}""")
        assertEquals(availability.body(), 403, availability.statusCode())
    }

    @Test
    fun eachIosSourceIsRefusedBeforeConsentDiscardedWhenDeclinedAndStoredOnceWhenAccepted() {
        val studyId = iosStudy("iOS source routes")
        val iphone = enrollIphone(studyId)
        val stored = IosSourceTables.BY_SOURCE.keys

        // No decision yet: every route refuses, and nothing is stored.
        for (source in stored) {
            val refused = upload(iphone, source, listOf(record(source)))
            assertEquals("${source.id}: ${refused.body()}", 403, refused.statusCode())
        }
        assertEquals(stored.associateWith { 0 }, stored.associateWith { rows(it, iphone) })

        val declined = setOf(IosCollectionSource.BATTERY)
        assertEquals(200, acknowledge(iphone, declined).statusCode())

        for (source in stored) {
            val row = record(source)
            val receipt = receipt(upload(iphone, source, listOf(row)), source)
            if (source in declined) {
                assertEquals(source.id, setOf(row.recordId), receipt.discardedIds)
                assertEquals(source.id, 0, rows(source, iphone))
                continue
            }
            assertEquals(source.id, setOf(row.recordId), receipt.acceptedIds)
            // A resend of the same row is confirmed without a second row.
            assertEquals(source.id, setOf(row.recordId), receipt(upload(iphone, source, listOf(row)), source).acceptedIds)
            assertEquals(source.id, 1, rows(source, iphone))
            assertStoredAsCaptured(source, row, iphone)
        }

        // The same record id with other content is a rejected row, never a silent overwrite.
        val first = record(IosCollectionSource.SCREEN_STATE) as IosScreenStateEvent
        receipt(upload(iphone, IosCollectionSource.SCREEN_STATE, listOf(first)), IosCollectionSource.SCREEN_STATE)
        val changed = upload(iphone, IosCollectionSource.SCREEN_STATE, listOf(first.copy(state = IosScreenState.off)))
        assertEquals(changed.body(), 400, changed.statusCode())
        val error = mapper.readTree(changed.body())
        assertEquals(UploadLimits.UPLOAD_ROW_REJECTED_CODE, error.path("code").asText())
        assertEquals(UploadRowRejectionReason.CONTENT_DIFFERS.name, error.path("rejectedRows")[0].path("reason").asText())

        // A route takes only its own record: a battery row is not a screen-state row.
        val wrongBody = upload(iphone, IosCollectionSource.SCREEN_STATE, listOf(record(IosCollectionSource.BATTERY)))
        assertEquals(wrongBody.body(), 400, wrongBody.statusCode())
    }

    @Test
    fun anIphoneKeyCannotReportAndroidDecisionsAndItsAndroidRowsAreNotAdmitted() {
        val studyId = iosStudy("iPhone Android decisions")
        val iphone = enrollIphone(studyId)
        assertEquals(200, acknowledge(iphone, emptySet()).statusCode())

        val android = AndroidCollectionAcknowledgment(
            flavour = AndroidFlavour.research,
            acknowledgedSources = setOf(AndroidCollectionSource.BATTERY),
            acknowledgedAt = OffsetDateTime.now(),
            settingsVersion = iphone.preview.manifest.settingsVersion,
            disclosureVersion = iphone.preview.manifest.participantPolicy.version,
            manifestDigest = iphone.preview.manifestDigest,
        )
        val refused = post(iphone, "${StudyApi.ANDROID_PATH}${StudyApi.COLLECTION_ACK_PATH}", mapper.writeValueAsString(android))
        assertEquals(refused.body(), 400, refused.statusCode())
        assertEquals(refused.body(), CollectionConsentContracts.COLLECTION_ACK_REJECTED_CODE,
            mapper.readTree(refused.body()).path("code").textValue())

        // An Android source has no decision on an iPhone, so its rows are discarded, never stored.
        val battery = """[{"id":"${UUID.randomUUID()}","timestamp":"2026-11-20T11:30:00Z","timezone":"UTC","levelPercent":50,
            "chargingState":"CHARGING","plugType":"AC","temperatureDeciC":250,"voltageMillivolts":4000,"health":"GOOD"}]"""
        val receipt = mapper.readValue(post(iphone, "${StudyApi.ANDROID_PATH}${StudyApi.BATTERY_PATH}", battery).body(),
            UploadReceipt::class.java)
        assertEquals(emptySet<Any>(), receipt.acceptedIds)
    }

    @Test
    fun aSettingsWriteNamingAnotherPlatformsSourceIsRefusedWithTheIdAndSection() {
        val studyId = iosStudy("Foreign source id")
        val settingUri = URI(
            "http://localhost:$testHttpPort${StudyApi.BASE}/$studyId${StudyApi.SETTINGS_PATH}/type/${StudySettingType.DataCollection}")
        val read = http.send(HttpRequest.newBuilder(settingUri)
            .header("Authorization", "Bearer ${activeFixtureToken(testUser1)}").GET().build(),
            HttpResponse.BodyHandlers.ofString())
        assertEquals(read.body(), 200, read.statusCode())
        val setting = mapper.readTree(read.body()) as com.fasterxml.jackson.databind.node.ObjectNode
        (setting.path("android").path("sources") as com.fasterxml.jackson.databind.node.ObjectNode)
            .putObject(IosCollectionSource.SCREEN_STATE.id).put("enabled", true)
        val response = http.send(HttpRequest.newBuilder(settingUri)
            .header("Authorization", "Bearer ${activeFixtureToken(testUser1)}")
            .header("Content-Type", "application/json")
            .header("If-Match", read.headers().firstValue("ETag").orElseThrow())
            .method("PATCH", HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(setting)))
            .build(), HttpResponse.BodyHandlers.ofString())
        assertEquals(response.body(), 400, response.statusCode())
        assertTrue(response.body(), response.body().contains("android section does not accept ios_screen_state"))
        // Nothing was stored.
        val after = clientUser1.studyApi.getStudySetting(studyId, StudySettingType.DataCollection) as CollectionSettings
        assertTrue(after.android.rejectedSourceIds.isEmpty())
    }

    @Test
    fun erasureAndWithdrawalRemoveEveryIosSourceRow() {
        val studyId = iosStudy("iOS erasure")
        val erased = enrollIphone(studyId)
        val withdrawn = enrollIphone(studyId)
        val kept = enrollIphone(studyId)
        for (iphone in listOf(erased, withdrawn, kept)) {
            assertEquals(200, acknowledge(iphone, emptySet()).statusCode())
            for (source in IosSourceTables.BY_SOURCE.keys) {
                assertEquals(source.id, 1, receipt(upload(iphone, source, listOf(record(source))), source).acceptedIds.size)
            }
        }
        val orchestrator = DataDeletionOrchestrator(
            testServer.context.getBean(StorageResolver::class.java), Mockito.mock(AuditingManager::class.java),
        )
        for ((iphone, mode) in listOf(erased to DataDeletionMode.COLLECTED_DATA_PURGE,
            withdrawn to DataDeletionMode.WITHDRAW_AND_ERASE)) {
            // As the study's researcher requests it: row security scoped to this study.
            RLSRequestContext.withContext(RLSConnectionContext("ios-erasure-test", setOf(studyId), isAdmin = false)) {
                val operation = orchestrator.quarantineParticipant(studyId, iphone.participantId, mode, "ios-erasure-test", UUID.randomUUID())
                assertEquals("COMPLETED", orchestrator.eraseNow(operation, studyId, "ios-erasure-test").status)
            }
            for (source in IosSourceTables.BY_SOURCE.keys) assertEquals("${source.id} after $mode", 0, rows(source, iphone))
        }
        for (source in IosSourceTables.BY_SOURCE.keys) assertEquals(source.id, 1, rows(source, kept))
    }

    /** A study collecting every iOS source, with its disclosure published. */
    private fun iosStudy(title: String): UUID {
        val studyId = clientUser1.studyApi.createStudy(Study(title = title, contact = "tests@openlattice.com"))
        clientUser1.studyApi.updateStudy(studyId, StudyUpdate(
            modules = mapOf(StudyFeature.CHRONICLE_DATA_COLLECTION to emptyMap<String, Any>()),
        ))
        val settings = clientUser1.studyApi.getStudySetting(studyId, StudySettingType.DataCollection) as CollectionSettings
        clientUser1.studyApi.updateStudySettings(studyId, StudySettingType.DataCollection, settings.copy(
            ios = IosCollectionSection(IosCollectionSource.activeSources.associateWith { IosSourceSetting.defaultFor(it).withEnabled(true) }),
        ))
        clientUser1.studyApi.updateStudySettings(studyId, StudySettingType.ParticipantPolicy, TestDataFactory.participantPolicy())
        return studyId
    }

    /** Enrolls an iPhone through the public invitation protocol: the iOS preview, then the enroll it binds. */
    private fun enrollIphone(studyId: UUID): Iphone {
        val participant = TestDataFactory.participant(ParticipationStatus.ENROLLED)
        clientUser1.studyApi.registerParticipant(studyId, participant)
        val code = RLSRequestContext.withContext(RLSConnectionContext("ios-route-test", setOf(studyId), isAdmin = false)) {
            testServer.context.getBean(ParticipantFormAccessService::class.java).createAccessCode(
                studyId, participant.participantId, ParticipantFormKind.ENROLLMENT, null, null, null,
                ParticipantAccessCodeIssuerType.RESEARCHER, "ios-route-test",
            ).accessCode
        }
        val publicApi = RetrofitClientFactory.newClient(Environment.TESTING_CHRONICLE).create(StudyApi::class.java)
        val preview = publicApi.getEnrollmentPreviewV4(studyId, participant.participantId, code, CollectionPlatform.ios)
        val sourceRandomDeviceId = UUID.randomUUID().toString()
        val rawKey = UUID.randomUUID().toString().replace("-", "")
        val proposedKey = "ck_${rawKey.take(ApiKeyService.PREFIX_LENGTH)}_$rawKey"
        val enrolled = publicApi.enrollV4(
            studyId = studyId,
            participantId = participant.participantId,
            sourceRandomDeviceId = sourceRandomDeviceId,
            datasource = IOSDevice("iPhone", "iOS", "iPhone16,1", "iPhone", "18.1", sourceRandomDeviceId),
            enrollmentCode = code,
            manifestDigest = preview.manifestDigest,
            enrollmentAttemptId = UUID.randomUUID().toString(),
            proposedApiKey = proposedKey,
        )
        return Iphone(studyId, participant.participantId, sourceRandomDeviceId, requireNotNull(enrolled.apiKey), preview)
    }

    private fun acknowledge(iphone: Iphone, declined: Set<IosCollectionSource>): HttpResponse<String> {
        val enabled = iphone.preview.manifest.collectionSettings.sources.filterValues { it.enabled }.keys
            .map { it as IosCollectionSource }.toSet()
        val acknowledgment = IosCollectionAcknowledgment(
            build = IosBuild.research,
            acknowledgedSources = enabled - declined,
            declinedSources = declined,
            acknowledgedAt = OffsetDateTime.now(),
            settingsVersion = iphone.preview.manifest.settingsVersion,
            disclosureVersion = iphone.preview.manifest.participantPolicy.version,
            manifestDigest = iphone.preview.manifestDigest,
        )
        return post(iphone, "${StudyApi.IOS_PATH}${StudyApi.COLLECTION_ACK_PATH}", mapper.writeValueAsString(acknowledgment))
    }

    private fun upload(iphone: Iphone, source: IosCollectionSource, rows: List<IosSourceRecord>): HttpResponse<String> =
        send(iphone, checkNotNull(source.uploadPath).replace("{studyId}", iphone.studyId.toString())
            .replace("{participantId}", iphone.participantId), mapper.writeValueAsString(rows))

    private fun post(iphone: Iphone, path: String, body: String): HttpResponse<String> =
        send(iphone, "${StudyApi.V4_BASE}/${iphone.studyId}${StudyApi.PARTICIPANT_PATH}/${iphone.participantId}$path", body)

    private fun send(iphone: Iphone, path: String, body: String): HttpResponse<String> = http.send(
        HttpRequest.newBuilder(URI("http://localhost:$testHttpPort$path"))
            .header(API_KEY_HEADER, iphone.apiKey)
            .header(ChronicleHeaders.RANDOM_DEVICE_ID_HEADER, iphone.sourceRandomDeviceId)
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build(),
        HttpResponse.BodyHandlers.ofString(),
    )

    private fun receipt(response: HttpResponse<String>, source: IosCollectionSource): UploadReceipt {
        assertEquals("${source.id}: ${response.body()}", 200, response.statusCode())
        return mapper.readValue(response.body(), UploadReceipt::class.java)
    }

    private fun rows(source: IosCollectionSource, iphone: Iphone): Int = hds.connection.use { connection ->
        connection.prepareStatement(
            "SELECT count(*) FROM ${IosSourceTables.BY_SOURCE.getValue(source).name} WHERE study_id = ? AND participant_id = ?",
        ).use {
            it.setObject(1, iphone.studyId); it.setString(2, iphone.participantId)
            it.executeQuery().use { result -> result.next(); result.getInt(1) }
        }
    }

    /** The phone's own time and zone are stored as captured. */
    private fun assertStoredAsCaptured(source: IosCollectionSource, row: IosSourceRecord, iphone: Iphone) {
        hds.connection.use { connection ->
            connection.prepareStatement(
                "SELECT recorded_at, timezone, producer_version FROM ${IosSourceTables.BY_SOURCE.getValue(source).name} " +
                    "WHERE study_id = ? AND participant_id = ? AND record_id = ?",
            ).use {
                it.setObject(1, iphone.studyId); it.setString(2, iphone.participantId); it.setObject(3, row.recordId)
                it.executeQuery().use { result ->
                    assertTrue(result.next())
                    assertEquals(source.id, row.recordedAt.toInstant(), result.getObject(1, OffsetDateTime::class.java).toInstant())
                    assertEquals(source.id, row.zone, result.getString(2))
                    assertEquals(source.id, row.producerVersion, result.getString(3))
                }
            }
        }
    }

    private fun record(source: IosCollectionSource): IosSourceRecord = IosSourceRecordFixtures.record(source, captured)
}
