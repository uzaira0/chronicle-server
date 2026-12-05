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
        return beginUsageEnrollmentFixture(studyId, participant.participantId, TestDataFactory.androidDevice())
            .also(::acknowledgeUsageFixture)
    }

    private fun phone(
        enrollment: UsageEnrollmentFixture,
        path: String,
        body: String? = null,
        apiKey: String = enrollment.replay.proposedApiKey,
    ): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI("http://localhost:$testHttpPort${StudyApi.V4_BASE}/${enrollment.replay.studyId}" +
            "${StudyApi.PARTICIPANT_PATH}/${enrollment.replay.participantId}$path"))
            .header(API_KEY_HEADER, apiKey)
            .header(ChronicleHeaders.RANDOM_DEVICE_ID_HEADER, enrollment.replay.device.randomDeviceId)
            .header("Accept", "application/json")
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
}
