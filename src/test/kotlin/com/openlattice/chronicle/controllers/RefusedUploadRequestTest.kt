package com.openlattice.chronicle.controllers

import com.fasterxml.jackson.databind.node.ObjectNode
import com.geekbeast.mappers.mappers.ObjectMappers
import com.geekbeast.retrofit.RhizomeRetrofitCallException
import com.openlattice.chronicle.ChronicleServerTests
import com.openlattice.chronicle.ScopedLogCapture
import com.openlattice.chronicle.UsageEnrollmentFixtures.UsageEnrollmentFixture
import com.openlattice.chronicle.UsageEnrollmentFixtures.enrollUsageFixture
import com.openlattice.chronicle.UsageEnrollmentFixtures.prepareUsageFixture
import com.openlattice.chronicle.android.ChronicleUsageEvent
import com.openlattice.chronicle.data.ParticipationStatus
import com.openlattice.chronicle.generated.ChronicleHeaders
import com.openlattice.chronicle.generated.UploadLimits
import com.openlattice.chronicle.observability.ChronicleMetrics
import com.openlattice.chronicle.services.upload.UploadRefusalRecorder
import com.openlattice.chronicle.study.Study
import com.openlattice.chronicle.study.StudyApi
import com.openlattice.chronicle.util.API_KEY_HEADER
import com.openlattice.chronicle.util.tests.TestDataFactory
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.EnumSet
import com.openlattice.chronicle.authorization.AccessCheck
import com.openlattice.chronicle.authorization.AclKey
import com.openlattice.chronicle.authorization.Permission
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A request the server refuses as a whole reaches no table. The server's own record of it is one log line with the
 * status, the error id and the reason as fields, and a count by refusal code; neither repeats anything from the body.
 * Also here: a row of a list body that breaks one of its constraints refuses the request, on an upload route and on a
 * route that is not an upload.
 */
class RefusedUploadRequestTest : ChronicleServerTests() {
    private val mapper = ObjectMappers.newJsonMapper()
    private val http = HttpClient.newHttpClient()

    private data class Enrolled(val studyId: UUID, val participantId: String, val fixture: UsageEnrollmentFixture)

    private fun study(title: String): UUID =
        clientUser1.studyApi.createStudy(Study(title = title, contact = "tests@openlattice.com"))

    private fun enrolled(): Enrolled {
        val studyId = study("Refused upload request")
        prepareUsageFixture(clientUser1, studyId)
        val participant = TestDataFactory.participant(ParticipationStatus.ENROLLED)
        clientUser1.studyApi.registerParticipant(studyId, participant)
        return Enrolled(studyId, participant.participantId, enrollUsageFixture(studyId, participant.participantId))
    }

    private fun post(enrolled: Enrolled, path: String, body: String): HttpResponse<String> = http.send(
        HttpRequest.newBuilder(URI("http://localhost:$testHttpPort${StudyApi.V4_BASE}/${enrolled.studyId}" +
            "${StudyApi.PARTICIPANT_PATH}/${enrolled.participantId}$path"))
            .header(API_KEY_HEADER, enrolled.fixture.replay.proposedApiKey)
            .header(ChronicleHeaders.RANDOM_DEVICE_ID_HEADER, enrolled.fixture.replay.device.randomDeviceId)
            .header(ChronicleHeaders.APP_BUILD_HEADER, "android/107")
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build(),
        HttpResponse.BodyHandlers.ofString(),
    )

    @Test
    fun aBodyWithAPropertyThisServerDoesNotKnowLeavesOneLineThatNamesItAndNeverItsValue() {
        val enrolled = enrolled()
        val template = TestDataFactory.chronicleUsageEvents(count = 1).single() as ChronicleUsageEvent
        val row = mapper.valueToTree<ObjectNode>(template.copy(clientEventId = UUID.randomUUID()))
        row.put("screenBrightness", "MARKER-VALUE-b1f7")
        val counted = ChronicleMetrics.uploadRequestsRefused.labels(UploadRefusalRecorder.BODY_UNREADABLE).get()

        val (response, lines) = ScopedLogCapture(ChronicleServerExceptionHandler::class.java,
            pattern = "%p|%X{httpStatus}|%X{errorId}|%X{errorClass}|%X{errorCause}|%X{httpPath}|%m").use { log ->
            post(enrolled, StudyApi.ANDROID_PATH, mapper.writeValueAsString(listOf(row))) to log.messages.toList()
        }

        assertEquals(response.body(), 400, response.statusCode())
        val error = mapper.readTree(response.body())
        assertFalse(response.body(), response.body().contains("MARKER-VALUE-b1f7"))
        assertFalse(response.body(), error.path("code").asText() == UploadLimits.UPLOAD_ROW_REJECTED_CODE)
        val errorId = error.path("errorId").asText()
        assertTrue(response.body(), errorId.isNotBlank())
        val line = lines.single { it.contains("Unreadable request body") }
        assertTrue(line, line.startsWith("WARN|400|$errorId|org.springframework.http.converter.HttpMessageNotReadableException|" +
            "com.fasterxml.jackson.databind.exc.UnrecognizedPropertyException|"))
        assertTrue(line, line.contains("unknownProperty=screenBrightness"))
        assertTrue(line, line.contains("path=[0].screenBrightness"))
        assertTrue(lines.toString(), lines.none { it.contains("MARKER-VALUE-b1f7") })
        assertTrue(lines.toString(), lines.none { it.contains(enrolled.participantId) })
        assertEquals(counted + 1, ChronicleMetrics.uploadRequestsRefused.labels(UploadRefusalRecorder.BODY_UNREADABLE).get(), 0.0)
    }

    @Test
    fun anUploadRowThatBreaksAConstraintRefusesTheUpload() {
        val enrolled = enrolled()
        val row = """{"id":"${UUID.randomUUID()}","sensor":"accelerometer","timestamp":"2026-12-18T12:00:00Z","timezone":"%s","x":0.1}"""
        val counted = ChronicleMetrics.uploadRequestsRefused.labels(UploadRefusalRecorder.BAD_REQUEST).get()

        val refused = post(enrolled, StudyApi.ANDROID_PATH + StudyApi.SENSORS_PATH + StudyApi.RECEIPT_PATH,
            "[${row.format("America/Santiago")},${row.format("")}]")

        assertEquals(refused.body(), 400, refused.statusCode())
        val error = mapper.readTree(refused.body())
        // The row's own defect: the phone reports it, the server does not count it as a refused request.
        assertEquals(refused.body(), UploadLimits.UPLOAD_ROW_REJECTED_CODE, error.path("code").asText())
        assertTrue(refused.body(), error.path("details").any { it.asText().startsWith("[1].timezone: ") })
        assertEquals(counted, ChronicleMetrics.uploadRequestsRefused.labels(UploadRefusalRecorder.BAD_REQUEST).get(), 0.0)
    }

    @Test
    fun aRowOfAListBodyThatBreaksAConstraintRefusesARequestThatIsNotAnUpload() {
        val studyId = study("List body validation")
        val read = AccessCheck(AclKey(studyId), EnumSet.of(Permission.READ))
        val refused = assertThrows(RhizomeRetrofitCallException::class.java) {
            clientUser1.authorizationsApi.checkAuthorizations(setOf(read, AccessCheck(AclKey(studyId), EnumSet.noneOf(Permission::class.java))))
        }
        assertEquals(refused.body, 400, refused.code)
        assertTrue(refused.body, mapper.readTree(refused.body).path("details").any { it.asText().contains("permissions: ") })

        // With every row valid the request reaches the controller.
        assertEquals(1, clientUser1.authorizationsApi.checkAuthorizations(setOf(read)).count())
    }
}
