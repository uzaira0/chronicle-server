package com.openlattice.chronicle.filters

import com.openlattice.chronicle.collection.AndroidCollectionSection
import com.openlattice.chronicle.collection.AndroidSourceSetting
import com.openlattice.chronicle.collection.CollectionSettings
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.geekbeast.mappers.mappers.ObjectMappers
import com.openlattice.chronicle.ChronicleServerTests
import com.openlattice.chronicle.UsageEnrollmentFixtures.UsageEnrollmentFixture
import com.openlattice.chronicle.UsageEnrollmentFixtures.acknowledgeUsageFixture
import com.openlattice.chronicle.UsageEnrollmentFixtures.beginUsageEnrollmentFixture
import com.openlattice.chronicle.UsageEnrollmentFixtures.prepareUsageFixture
import com.openlattice.chronicle.data.ParticipationStatus
import com.openlattice.chronicle.generated.ChronicleHeaders
import com.openlattice.chronicle.generated.UploadLimits
import com.openlattice.chronicle.observability.ChronicleMetrics
import com.openlattice.chronicle.study.Study
import com.openlattice.chronicle.study.StudyApi
import com.openlattice.chronicle.study.StudySettingType
import com.openlattice.chronicle.util.API_KEY_HEADER
import com.openlattice.chronicle.util.tests.TestDataFactory
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Android 95 sends the rows a server refused by name once more the first time it sees a new release in
 * X-Chronicle-Server-Release, read from the status poll and from every upload reply. The test server is given
 * RELEASE_VERSION as a self-host bundle gives it.
 */
class ServerReleaseHeaderTest : ChronicleServerTests() {
    private val http = HttpClient.newHttpClient()
    private val mapper = ObjectMappers.newJsonMapper()

    private fun enrolledPhone(): UsageEnrollmentFixture {
        val studyId = clientUser1.studyApi.createStudy(Study(title = "Server release header", contact = "tests@openlattice.com"))
        prepareUsageFixture(clientUser1, studyId)
        // Battery samples of a study that does not collect them are discarded, never compared with a stored row.
        val settings = clientUser1.studyApi.getStudySetting(studyId, StudySettingType.DataCollection) as CollectionSettings
        clientUser1.studyApi.updateStudySettings(studyId, StudySettingType.DataCollection,
            settings.copy(android = AndroidCollectionSection(settings.android.sources +
            (AndroidCollectionSource.BATTERY to AndroidSourceSetting.defaultFor(AndroidCollectionSource.BATTERY).withEnabled(true)))))
        val participant = TestDataFactory.participant(ParticipationStatus.ENROLLED)
        clientUser1.studyApi.registerParticipant(studyId, participant)
        return beginUsageEnrollmentFixture(studyId, participant.participantId)
            .also(::acknowledgeUsageFixture)
    }

    private fun phone(
        enrollment: UsageEnrollmentFixture,
        path: String,
        body: String? = null,
        apiKey: String = enrollment.replay.proposedApiKey,
        headers: Map<String, String> = emptyMap(),
    ): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI("http://localhost:$testHttpPort${StudyApi.V4_BASE}/${enrollment.replay.studyId}" +
            "${StudyApi.PARTICIPANT_PATH}/${enrollment.replay.participantId}$path"))
            .header(API_KEY_HEADER, apiKey)
            .header(ChronicleHeaders.RANDOM_DEVICE_ID_HEADER, enrollment.replay.device.randomDeviceId)
            .header("Accept", "application/json")
        headers.forEach { (name, value) -> request.header(name, value) }
        if (body != null) {
            request.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body))
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun battery(id: UUID, levelPercent: Int) = """
        [{"id":"$id","timestamp":"2026-10-29T12:00:00Z","timezone":"America/Santiago","levelPercent":$levelPercent,
          "chargingState":"CHARGING","plugType":"AC","temperatureDeciC":250,"voltageMillivolts":4000,"health":"GOOD"}]
    """.trimIndent()

    private fun assertNamesTheRelease(response: HttpResponse<String>, status: Int) {
        assertEquals(response.body(), status, response.statusCode())
        assertEquals(response.body(), listOf(TEST_SERVER_RELEASE),
            response.headers().allValues(ChronicleHeaders.SERVER_RELEASE_HEADER))
    }

    @Test
    fun theStatusPollAndEveryUploadReplyNameTheBundledRelease() {
        val enrollment = enrolledPhone()
        assertNamesTheRelease(phone(enrollment, StudyApi.STATUS_PATH), 200)

        val sample = UUID.randomUUID()
        assertNamesTheRelease(phone(enrollment, StudyApi.ANDROID_PATH + StudyApi.BATTERY_PATH, battery(sample, 50)), 200)
        // The same row with another value: the reply that quarantines it on the phone names the release too.
        val refused = phone(enrollment, StudyApi.ANDROID_PATH + StudyApi.BATTERY_PATH, battery(sample, 51))
        assertNamesTheRelease(refused, 400)
        val error = mapper.readTree(refused.body())
        assertEquals(UploadLimits.UPLOAD_ROW_REJECTED_CODE, error.path("code").asText())
        assertEquals(sample.toString(), error.path("rejectedRows").single().path("id").asText())

        // Refused before any controller runs: an unknown device key.
        assertNamesTheRelease(phone(enrollment, StudyApi.STATUS_PATH, apiKey = "ck_unknown0_" + "0".repeat(32)), 401)
    }

    /**
     * An app names the oldest server release it works with. A server older than that answers every request of the
     * app the same way, before reading a body, so the phone keeps its rows until the server is updated.
     */
    @Test
    fun anAppThatNeedsANewerReleaseIsAnsweredBeforeItsUploadIsRead() {
        val enrollment = enrolledPhone()
        // TEST_SERVER_RELEASE is a prerelease name, so the release it leads up to is newer than this server.
        val newer = TEST_SERVER_RELEASE.substringBefore('-')
        check(newer != TEST_SERVER_RELEASE)
        val refusedBefore = ChronicleMetrics.uploadRequestsRefused.labels(UploadLimits.SERVER_UPDATE_REQUIRED_CODE).get()
        fun floor(release: String) = mapOf(ChronicleHeaders.MIN_SERVER_RELEASE_HEADER to release,
            ChronicleHeaders.APP_BUILD_HEADER to "android/107")

        val refused = phone(enrollment, StudyApi.ANDROID_PATH + StudyApi.BATTERY_PATH, "not a JSON body",
            headers = floor(newer) + ("Accept-Language" to "es"))
        assertNamesTheRelease(refused, 400)
        val error = mapper.readTree(refused.body())
        assertEquals(UploadLimits.SERVER_UPDATE_REQUIRED_CODE, error.path("code").asText())
        assertEquals(UploadLimits.SERVER_UPDATE_REQUIRED_TYPE, error.path("type").asText())
        assertEquals("Este servidor debe actualizarse antes de poder aceptar datos de esta versión de la aplicación Chronicle.",
            error.path("message").asText())
        assertEquals(refused.body(), false, error.path("errorId").asText().isBlank())
        // Not an upload: the poll that tells the app what to collect is answered the same way.
        val poll = phone(enrollment, StudyApi.STATUS_PATH, headers = floor("v$newer"))
        assertNamesTheRelease(poll, 400)
        assertEquals(UploadLimits.SERVER_UPDATE_REQUIRED_CODE, mapper.readTree(poll.body()).path("code").asText())
        assertEquals(refusedBefore + 2,
            ChronicleMetrics.uploadRequestsRefused.labels(UploadLimits.SERVER_UPDATE_REQUIRED_CODE).get(), 0.0)

        // The same body from an app this server can serve is read, and refused for what it is.
        val unreadable = phone(enrollment, StudyApi.ANDROID_PATH + StudyApi.BATTERY_PATH, "not a JSON body",
            headers = floor(TEST_SERVER_RELEASE))
        assertNamesTheRelease(unreadable, 400)
        assertEquals(unreadable.body(), false,
            mapper.readTree(unreadable.body()).path("code").asText() == UploadLimits.SERVER_UPDATE_REQUIRED_CODE)
        // A name that has no place in the release order refuses nothing; neither does an older floor.
        for (name in listOf("development", "2026.12", "2026.12.4.1", "2026.11.30")) {
            assertNamesTheRelease(phone(enrollment, StudyApi.STATUS_PATH, headers = floor(name)), 200)
        }
        // A request without a valid key is refused for its key, as before.
        assertNamesTheRelease(phone(enrollment, StudyApi.STATUS_PATH, apiKey = "ck_unknown0_" + "0".repeat(32),
            headers = floor(newer)), 401)
    }
}
