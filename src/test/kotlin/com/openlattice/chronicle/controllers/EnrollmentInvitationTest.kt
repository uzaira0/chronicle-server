package com.openlattice.chronicle.controllers

import com.openlattice.chronicle.collection.CollectionPlatform
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.IosBuild
import com.openlattice.chronicle.collection.IosCollectionAcknowledgment
import com.openlattice.chronicle.collection.IosCollectionSource
import com.geekbeast.mappers.mappers.ObjectMappers
import com.geekbeast.retrofit.RhizomeRetrofitCallException
import com.openlattice.chronicle.ChronicleServerTests
import com.openlattice.chronicle.awaitSessionsBlockedBy
import com.openlattice.chronicle.UsageEnrollmentFixtures.EnrollmentDevice
import com.openlattice.chronicle.UsageEnrollmentFixtures.enrolledDeviceId
import com.openlattice.chronicle.UsageEnrollmentFixtures.storedUsageEventIds
import com.openlattice.chronicle.UsageEnrollmentFixtures.beginUsageEnrollmentFixture
import com.openlattice.chronicle.UsageEnrollmentFixtures.acknowledgeUsageFixture
import com.openlattice.chronicle.UsageEnrollmentFixtures.enrollUsageFixture
import com.openlattice.chronicle.UsageEnrollmentFixtures.newUsageEnrollment
import com.openlattice.chronicle.UsageEnrollmentFixtures.prepareUsageFixture
import com.openlattice.chronicle.UsageEnrollmentFixtures.submitUsageEnrollment
import com.openlattice.chronicle.auditing.AuditEventType
import com.openlattice.chronicle.client.Environment
import com.openlattice.chronicle.client.RetrofitClientFactory
import com.openlattice.chronicle.data.ParticipationStatus
import com.openlattice.chronicle.generated.ChronicleHeaders
import com.openlattice.chronicle.generated.EnrollmentAttemptContracts
import com.openlattice.chronicle.i18n.Messages
import com.openlattice.chronicle.services.apikeys.ApiKeyService
import com.openlattice.chronicle.services.participantaccess.lockDeviceEvidence
import com.openlattice.chronicle.services.studies.CollectionHaltedException
import com.openlattice.chronicle.services.studies.CollectionUploadRequest
import com.openlattice.chronicle.services.studies.ParticipantCollectionAcknowledgmentService
import com.openlattice.chronicle.services.studies.StudyService
import com.openlattice.chronicle.services.upload.AppDataUploadService
import com.openlattice.chronicle.sources.IOSDevice
import com.openlattice.chronicle.storage.rls.RLSRequestContext
import com.openlattice.chronicle.storage.withTransaction
import com.openlattice.chronicle.study.Study
import com.openlattice.chronicle.study.ParticipantDataType
import com.openlattice.chronicle.study.StudyApi
import com.openlattice.chronicle.study.StudyUpdate
import com.openlattice.chronicle.util.API_KEY_HEADER
import com.openlattice.chronicle.util.tests.TestDataFactory
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** The QR dialog shows the link already sent, and a study edit during consent, through the real routes. */
class EnrollmentInvitationTest : ChronicleServerTests() {
    private val mapper = ObjectMappers.newJsonMapper()
    private val http = HttpClient.newHttpClient()
    private val publicApi = RetrofitClientFactory.newClient(Environment.TESTING_CHRONICLE).create(StudyApi::class.java)

    private fun request(path: String, method: String = "GET", body: String = "", token: String = activeFixtureToken(testUser1)) =
        http.send(
            HttpRequest.newBuilder(URI("http://localhost:$testHttpPort/chronicle/v3$path"))
                .header("Authorization", "Bearer $token")
                .header("Content-Type", "application/json")
                .method(method, if (body.isEmpty()) HttpRequest.BodyPublishers.noBody() else HttpRequest.BodyPublishers.ofString(body))
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )

    private fun registeredParticipant(title: String, participantId: String? = null): Pair<UUID, String> {
        val studyId = clientUser1.studyApi.createStudy(Study(title = title, contact = "tests@openlattice.com"))
        prepareUsageFixture(clientUser1, studyId)
        val fixture = TestDataFactory.participant(ParticipationStatus.ENROLLED)
        val participant = if (participantId == null) fixture else fixture.copy(participantId = participantId)
        clientUser1.studyApi.registerParticipant(studyId, participant)
        return studyId to participant.participantId
    }

    @Test
    fun androidEnrollmentRequiresBuild106BeforeBindingTheInvitation() {
        val (study, participant) = registeredParticipant("Android enrollment version")
        val (replay, _) = newUsageEnrollment(study, participant)
        val url = URI("http://localhost:$testHttpPort/chronicle/v4/study/$study/participant/$participant/enroll")
        val body = mapper.writeValueAsBytes(replay.device.metadata)
        assertTrue(!mapper.readTree(body).has("sharedDevice"))
        fun enroll(vararg builds: String): HttpResponse<String> {
            val request = HttpRequest.newBuilder(url)
                .header("Content-Type", "application/json")
                .header(ChronicleHeaders.RANDOM_DEVICE_ID_HEADER, replay.device.randomDeviceId)
                .header(ChronicleHeaders.ENROLLMENT_CODE_HEADER, replay.enrollmentCode)
                .header(ChronicleHeaders.MANIFEST_DIGEST_HEADER, replay.manifestDigest)
                .header(ChronicleHeaders.ENROLLMENT_ATTEMPT_ID_HEADER, replay.enrollmentAttemptId)
                .header(ChronicleHeaders.PROPOSED_API_KEY_HEADER, replay.proposedApiKey)
            builds.forEach { request.header(ChronicleHeaders.APP_BUILD_HEADER, it) }
            return http.send(request.POST(HttpRequest.BodyPublishers.ofByteArray(body)).build(), HttpResponse.BodyHandlers.ofString())
        }
        // The released 104 client sends neither version header. A valid invitation must still be usable afterwards.
        val refused = listOf(enroll(), enroll("android/104"), enroll("android/105"), enroll("ios/106"),
            enroll("android/106x"), enroll("android/106", "android/105"), enroll("android/106,android/105"),
            enroll("android/2147483648"))
        for (response in refused) {
            assertEquals(400, response.statusCode())
            assertEquals(Messages.get("error.enrollment.androidUpdateRequired"), mapper.readTree(response.body()).path("message").asText())
        }
        assertTrue(clientUser1.studyApi.getStudyDevices(study)[participant].isNullOrEmpty())
        assertEquals(200, enroll("android/106").statusCode())
        assertEquals(200, enroll("android/107").statusCode())
        assertEquals(1, clientUser1.studyApi.getStudyDevices(study).getValue(participant).size)
    }

    @Test
    fun androidEnrollmentReplaysAfterAnAppUpdateRemovesTheInstallationId() {
        val (studyId, participantId) = registeredParticipant("Android installation metadata")
        val sourceId = UUID.randomUUID().toString()
        val metadata = TestDataFactory.androidDevice().copy(device = sourceId)
        val enrolled = beginUsageEnrollmentFixture(studyId, participantId, EnrollmentDevice(sourceId, metadata))
        val retry = enrolled.replay.copy(device = EnrollmentDevice(sourceId, metadata.copy(device = "unknown")))
        val recovered = submitUsageEnrollment(retry)
        assertEquals(enrolled.replay.proposedApiKey, recovered.apiKey)
        assertEquals(enrolledDeviceId(enrolled), recovered.chronicleId.toString())
        acknowledgeUsageFixture(enrolled)
        val row = clientUser1.studyApi.getStudyDevices(studyId).getValue(participantId).single()
        assertEquals(enrolledDeviceId(enrolled), row.getValue("randomDeviceId").toString())
        val stored = mapper.readTree(mapper.writeValueAsString(row.getValue("sourceDevice")))
        assertEquals("unknown", stored.path("device").asText())
        assertEquals(metadata.model, stored.path("model").asText())
        assertTrue(!stored.toString().contains(sourceId))
    }

    @Test
    fun simultaneousAndroidAndIosAcknowledgmentsActivateExactlyOneDevice() {
        val (studyId, participantId) = registeredParticipant("Android and iOS enrollment race")
        val android = beginUsageEnrollmentFixture(studyId, participantId)
        val invitation = request("/study/$studyId/participant/$participantId/form-access-codes", "POST", """{"formKind":"ENROLLMENT"}""")
        assertEquals(invitation.body(), 200, invitation.statusCode())
        val code = mapper.readTree(invitation.body()).path("accessCode").asText()
        val preview = publicApi.getEnrollmentPreviewV4(studyId, participantId, code, CollectionPlatform.ios)
        val sourceDeviceId = UUID.randomUUID().toString()
        val raw = UUID.randomUUID().toString().replace("-", "")
        val enrolled = publicApi.enrollV4(studyId, participantId, sourceDeviceId,
            IOSDevice("iOS", "iPhone16,1", "iPhone", "18.1"), code,
            preview.manifestDigest, UUID.randomUUID().toString(), "ck_${raw.take(ApiKeyService.PREFIX_LENGTH)}_$raw")
        val iosHttp = RetrofitClientFactory.okHttpClient().addInterceptor { chain ->
            chain.proceed(chain.request().newBuilder().header(API_KEY_HEADER, checkNotNull(enrolled.apiKey)).build())
        }
        val iphone = RetrofitClientFactory.decorateWithOpenLatticeFactories(
            RetrofitClientFactory.createBaseRhizomeRetrofitBuilder(Environment.TESTING_CHRONICLE, iosHttp),
        ).build().create(StudyApi::class.java)
        val iosDecision = IosCollectionAcknowledgment(
            build = IosBuild.research,
            acknowledgedSources = preview.manifest.collectionSettings.sources.filterValues { it.enabled }.keys
                .filterIsInstance<IosCollectionSource>().toSet(),
            acknowledgedAt = OffsetDateTime.now(),
            settingsVersion = preview.manifest.settingsVersion,
            disclosureVersion = preview.manifest.participantPolicy.version,
            manifestDigest = preview.manifestDigest,
        )

        val attempts = mapOf(
            CollectionPlatform.android to { acknowledgeUsageFixture(android) },
            CollectionPlatform.ios to { iphone.reportCollectionAcknowledgmentIosV4(studyId, participantId, sourceDeviceId, iosDecision) },
        )
        val start = CyclicBarrier(2)
        val workers = Executors.newFixedThreadPool(2)
        try {
            val pending = attempts.mapValues { (_, acknowledge) ->
                workers.submit<Throwable?> {
                    start.await(10, TimeUnit.SECONDS)
                    runCatching { acknowledge() }.exceptionOrNull()
                }
            }
            val results = pending.mapValues { (_, future) -> future.get(15, TimeUnit.SECONDS) }
            val winner = results.filterValues { it == null }.keys.single()
            val refused = results.values.filterNotNull().single() as RhizomeRetrofitCallException
            assertEquals(409, refused.code)
            assertEquals(EnrollmentAttemptContracts.PARTICIPANT_DEVICE_ALREADY_ENROLLED_CODE,
                mapper.readTree(refused.body).path("code").asText())
            assertEquals(winner, clientUser1.studyApi.getStudyCollectionAcknowledgments(studyId).single().platform)
        } finally {
            workers.shutdownNow()
        }
    }

    @Test
    fun theLiveCodeIsShownAgainAndOnlyAnExplicitIssueReplacesIt() {
        val (studyId, participantId) = registeredParticipant("Live enrollment code")
        val base = "/study/$studyId/participant/$participantId"
        fun live() = request("$base/enrollment-code")
        fun issue() = mapper.readTree(request("$base/form-access-codes", "POST", """{"formKind":"ENROLLMENT"}""").body())
            .path("accessCode").asText()

        assertEquals(404, live().statusCode())
        val sent = issue()
        repeat(2) {
            val shown = live()
            assertEquals(shown.body(), 200, shown.statusCode())
            assertEquals(sent, mapper.readTree(shown.body()).path("accessCode").asText())
        }
        assertEquals(participantId, publicApi.getEnrollmentPreviewV4(studyId, participantId, sent, CollectionPlatform.android).manifest.participantId)
        assertEquals(403, request("$base/enrollment-code", token = activeFixtureToken(testUser2)).statusCode())

        val replacement = issue()
        assertNotEquals(sent, replacement)
        assertEquals(replacement, mapper.readTree(live().body()).path("accessCode").asText())
        val revoked = assertThrows(RhizomeRetrofitCallException::class.java) {
            publicApi.getEnrollmentPreviewV4(studyId, participantId, sent, CollectionPlatform.android)
        }
        assertEquals(401, revoked.code)

        // Once the phone binds it, the code is no longer a link the dialog can show.
        beginUsageEnrollmentFixture(studyId, participantId, accessCode = replacement)
        assertEquals(404, live().statusCode())
    }

    @Test
    fun aStudyEditDuringConsentIsAnsweredAsStudyChangedAndKeepsTheInvitation() {
        val (studyId, participantId) = registeredParticipant("Edited during consent")
        val (replay, _) = newUsageEnrollment(studyId, participantId)
        clientUser1.studyApi.updateStudy(studyId, StudyUpdate(title = "Edited during consent (revised)"))

        val changed = assertThrows(RhizomeRetrofitCallException::class.java) { submitUsageEnrollment(replay) }
        assertEquals(409, changed.code)
        assertEquals(EnrollmentAttemptContracts.ENROLLMENT_STUDY_CHANGED_CODE, mapper.readTree(changed.body).path("code").asText())
        assertEquals(true, changed.body.contains(Messages.en("error.enrollment.studyChanged")))

        // Opening the same link again shows the edited study and enrolls.
        val reopened = newUsageEnrollment(studyId, participantId, replay.device, accessCode = replay.enrollmentCode).first
        assertEquals(reopened.proposedApiKey, submitUsageEnrollment(reopened).apiKey)
    }

    @Test
    fun aNewInvitationStillIssuesButOnlyAnUnoccupiedParticipantCanBindANewDevice() {
        val (studyId, participantId) = registeredParticipant("One enrolled device")
        val first = enrollUsageFixture(studyId, participantId)
        val base = "/study/$studyId/participant/$participantId"
        val issued = request("$base/form-access-codes", "POST", """{"formKind":"ENROLLMENT"}""")
        assertEquals(issued.body(), 200, issued.statusCode())
        val code = mapper.readTree(issued.body()).path("accessCode").asText()
        val (second, _) = newUsageEnrollment(studyId, participantId, accessCode = code)

        val refusal = assertThrows(RhizomeRetrofitCallException::class.java) { submitUsageEnrollment(second) }
        assertEquals(409, refusal.code)
        assertEquals("PARTICIPANT_DEVICE_ALREADY_ENROLLED", mapper.readTree(refusal.body).path("code").asText())
        val stillLive = request("$base/enrollment-code")
        assertEquals(stillLive.body(), 200, stillLive.statusCode())
        assertEquals(code, mapper.readTree(stillLive.body()).path("accessCode").asText())
        val keys = testServer.context.getBean(ApiKeyService::class.java)
        assertNull(keys.authenticateApiKey(second.proposedApiKey))
        assertEquals(first.replay.proposedApiKey, submitUsageEnrollment(first.replay).apiKey)

        val usage = TestDataFactory.chronicleUsageEvents(count = 1)
        assertEquals(1, first.mobileApi.uploadAndroidUsageEventDataV4(
            studyId, participantId, first.replay.device.randomDeviceId, usage).acceptedIds.size)
        RLSRequestContext.withSystemContext {
            testServer.context.getBean(AppDataUploadService::class.java).drainEventStorage()
        }
        val savedRows = storedUsageEventIds(studyId, participantId)
        val before = clientUser1.studyApi.getParticipantsData(studyId, ParticipantDataType.AndroidAppUsage,
            setOf(participantId)).toList()
        val decisions = clientUser1.studyApi.getStudyCollectionAcknowledgments(studyId)
        assertEquals(1, before.size)
        assertEquals(1, decisions.size)
        val firstKeyId = checkNotNull(keys.authenticateApiKey(first.replay.proposedApiKey)).keyId
        val ended = request("/study/$studyId/api-keys/$firstKeyId", "DELETE")
        assertEquals(ended.body(), 200, ended.statusCode())
        val deniedUpload = assertThrows(RhizomeRetrofitCallException::class.java) {
            first.mobileApi.uploadAndroidUsageEventDataV4(studyId, participantId, first.replay.device.randomDeviceId,
                TestDataFactory.chronicleUsageEvents(count = 1))
        }
        assertEquals(401, deniedUpload.code)
        val delayedAttempt = assertThrows(RhizomeRetrofitCallException::class.java) { submitUsageEnrollment(first.replay) }
        assertEquals(401, delayedAttempt.code)
        val replacement = beginUsageEnrollmentFixture(studyId, participantId, second.device, accessCode = code)
        acknowledgeUsageFixture(replacement)
        val after = clientUser1.studyApi.getStudyCollectionAcknowledgments(studyId).associateBy { it.id }
        assertEquals(2, after.size)
        assertEquals(decisions.single().copy(currentConsentedSources = emptySet()), after.getValue(decisions.single().id))
        assertEquals(savedRows, storedUsageEventIds(studyId, participantId))
        assertEquals(before, clientUser1.studyApi.getParticipantsData(studyId, ParticipantDataType.AndroidAppUsage,
            setOf(participantId)).toList())
        assertEquals(ParticipationStatus.ENROLLED, clientUser1.studyApi.getStudyParticipants(studyId).single().participationStatus)
    }

    @Test
    fun uploadsAndAcknowledgmentReplaysAuthenticatedBeforeEndCannotWriteAfterIt() {
        val (studyId, participantId) = registeredParticipant("End before an authenticated upload writes")
        val device = enrollUsageFixture(studyId, participantId)
        val keys = testServer.context.getBean(ApiKeyService::class.java)
        val activeKey = checkNotNull(keys.authenticateApiKey(device.replay.proposedApiKey))
        val originalDecisions = clientUser1.studyApi.getStudyCollectionAcknowledgments(studyId)
        val workers = Executors.newFixedThreadPool(3)
        try {
            hds.connection.use { barrier ->
                barrier.autoCommit = false
                lockDeviceEvidence(barrier, checkNotNull(activeKey.randomDeviceId))
                val bearer = activeFixtureToken(testUser1)
                val end = workers.submit<HttpResponse<String>> {
                    request("/study/$studyId/api-keys/${activeKey.keyId}", "DELETE", token = bearer)
                }
                awaitSessionsBlockedBy(barrier, 1, Duration.ofSeconds(10))
                val upload = workers.submit<RhizomeRetrofitCallException> {
                    val usage = TestDataFactory.chronicleUsageEvents(count = 1)
                    assertThrows(RhizomeRetrofitCallException::class.java) {
                        device.mobileApi.uploadAndroidUsageEventDataV4(studyId, participantId, device.replay.device.randomDeviceId, usage)
                    }
                }
                val acknowledgment = workers.submit<RhizomeRetrofitCallException> {
                    assertThrows(RhizomeRetrofitCallException::class.java) { acknowledgeUsageFixture(device) }
                }
                awaitSessionsBlockedBy(barrier, 3, Duration.ofSeconds(10))
                barrier.commit()
                assertEquals(200, end.get(15, TimeUnit.SECONDS).statusCode())
                assertEquals(403, upload.get(15, TimeUnit.SECONDS).code)
                val rejectedAck = acknowledgment.get(15, TimeUnit.SECONDS)
                assertEquals(400, rejectedAck.code)
                assertTrue(rejectedAck.body.contains("no enrollment evidence receipt"))
                assertTrue(storedUsageEventIds(studyId, participantId).isEmpty())
                assertEquals(originalDecisions.single().copy(currentConsentedSources = emptySet()),
                    clientUser1.studyApi.getStudyCollectionAcknowledgments(studyId).single())
            }
        } finally {
            workers.shutdownNow()
        }
        // The old authenticated request must still fail when a different key makes the same UUID live again.
        val reenrolled = enrollUsageFixture(studyId, participantId, device.replay.device)
        val newKey = checkNotNull(keys.authenticateApiKey(reenrolled.replay.proposedApiKey))
        assertEquals(activeKey.randomDeviceId, newKey.randomDeviceId)
        assertNotEquals(activeKey.keyId, newKey.keyId)
        val uploads = testServer.context.getBean(ParticipantCollectionAcknowledgmentService::class.java)
        val staleRequest = CollectionUploadRequest(studyId, participantId, checkNotNull(activeKey.randomDeviceId),
            settingsVersion = null, decisionSeq = null, apiKeyId = activeKey.keyId)
        assertThrows(CollectionHaltedException::class.java) {
            uploads.withCollectionUploadRecheck(staleRequest, setOf(AndroidCollectionSource.USAGE_EVENTS), allowPartial = false) {
                error("The old key reached the write")
            }
        }
    }

    @Test
    fun aFailedKeyInstallationHasNoSuccessAuditAndAReplacementEnrolls() {
        val (studyId, participantId) = registeredParticipant("Failed key installation audit")
        val (otherStudy, sameParticipant) = registeredParticipant("Key previously used in another study", participantId)
        val other = enrollUsageFixture(otherStudy, sameParticipant)
        val failed = newUsageEnrollment(studyId, participantId).first
            .copy(proposedApiKey = other.replay.proposedApiKey)

        val refused = assertThrows(RhizomeRetrofitCallException::class.java) { submitUsageEnrollment(failed) }
        assertEquals(401, refused.code)
        assertEquals(listOf(false), enrollmentAuditOutcomes(studyId))

        enrollUsageFixture(studyId, participantId)
        assertEquals(listOf(false, true), enrollmentAuditOutcomes(studyId))
        assertEquals(1, clientUser1.studyApi.getStudyCollectionAcknowledgments(otherStudy).size)
        assertEquals(1, clientUser1.studyApi.getStudyCollectionAcknowledgments(studyId).size)
    }

    private fun enrollmentAuditOutcomes(studyId: UUID): List<Boolean> = hds.connection.use { connection ->
        connection.prepareStatement("""
            SELECT (data::jsonb ->> 'success')::boolean AS succeeded
            FROM audit WHERE study_id = ? AND audit_event_type = ? ORDER BY succeeded
        """.trimIndent()).use {
            it.setString(1, studyId.toString())
            it.setString(2, AuditEventType.DEVICE_ENROLLMENT.name)
            it.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getBoolean(1)) } }
        }
    }

    @Test
    fun aStudyPausedByItsDeadlineKeepsTheEnrolledDevice() {
        val (studyId, participantId) = registeredParticipant("Paused study keeps its device")
        val active = enrollUsageFixture(studyId, participantId)
        val activePath = "/study/$studyId/api-keys?participantId=$participantId"
        val beforePause = request(activePath)
        assertEquals(200, beforePause.statusCode())
        assertEquals(1, mapper.readTree(beforePause.body()).size())

        hds.connection.use { connection ->
            connection.prepareStatement("UPDATE study_limits SET study_ends = now() WHERE study_id = ?").use {
                it.setObject(1, studyId)
                assertEquals(1, it.executeUpdate())
            }
        }
        RLSRequestContext.withSystemContext {
            testServer.context.getBean(StudyService::class.java).pauseEnrolledParticipants(studyId)
        }
        assertEquals(ParticipationStatus.PAUSED, clientUser1.studyApi.getStudyParticipants(studyId).single().participationStatus)
        assertEquals(mapper.readTree(beforePause.body()), mapper.readTree(request(activePath).body()))
        assertEquals(active.replay.device.randomDeviceId,
            clientUser1.studyApi.getStudyCollectionAcknowledgments(studyId).single().sourceRandomDeviceId)
    }

    @Test
    fun aKeyWithoutAnAcknowledgmentDoesNotOccupyAnEnrollmentAfterReplacement() {
        val (studyId, participantId) = registeredParticipant("Replacement failed before acknowledgment")
        val first = enrollUsageFixture(studyId, participantId)
        val keys = testServer.context.getBean(ApiKeyService::class.java)
        val firstId = checkNotNull(keys.authenticateApiKey(first.replay.proposedApiKey)).keyId
        assertEquals(200, request("/study/$studyId/api-keys/$firstId", "DELETE").statusCode())
        val failed = beginUsageEnrollmentFixture(studyId, participantId)
        val (controlStudy, controlParticipant) = registeredParticipant("Same participant in another study", participantId)
        enrollUsageFixture(controlStudy, controlParticipant)
        val activePath = "/study/$studyId/api-keys?participantId=$participantId"
        val pending = request(activePath)
        assertEquals(pending.body(), 200, pending.statusCode())
        assertTrue(mapper.readTree(pending.body()).isEmpty)
        enrollUsageFixture(studyId, participantId)
        assertEquals(1, mapper.readTree(request(activePath).body()).size())
        val late = assertThrows(RhizomeRetrofitCallException::class.java) { acknowledgeUsageFixture(failed) }
        assertEquals(409, late.code)
        assertEquals("PARTICIPANT_DEVICE_ALREADY_ENROLLED", mapper.readTree(late.body).path("code").asText())
    }

    @Test
    fun grandfatheredDevicesCanBothUploadAndReplayWhileAThirdIsRefused() {
        val (studyId, participantId) = registeredParticipant("Grandfathered devices")
        val first = beginUsageEnrollmentFixture(studyId, participantId)
        val second = beginUsageEnrollmentFixture(studyId, participantId)
        acknowledgeUsageFixture(first)
        val keys = testServer.context.getBean(ApiKeyService::class.java)
        val firstKey = checkNotNull(keys.authenticateApiKey(first.replay.proposedApiKey))
        val secondKey = checkNotNull(keys.authenticateApiKey(second.replay.proposedApiKey))
        hds.connection.use { connection ->
            connection.withTransaction {
                // Restore the second pre-V15 acknowledgment into this synthetic study.
                connection.createStatement().use { it.execute("SET LOCAL session_replication_role = replica") }
                connection.prepareStatement("""
                    INSERT INTO participant_collection_acknowledgment (
                        id, study_id, participant_id, source_random_device_id, acknowledged_modules, acknowledged_at,
                        recorded_at, settings_version, collection_trigger, decision_seq, platform, build,
                        disclosure_version, manifest_digest, evidence_access_code_id, evidence_api_key_id
                    )
                    SELECT gen_random_uuid(), code.study_id, code.participant_id, ?, ack.acknowledged_modules,
                           ack.acknowledged_at, ack.recorded_at, code.enrollment_settings_version, 'ENROLLMENT', 1,
                           ack.platform, ack.build, code.enrollment_disclosure_version,
                           code.enrollment_manifest_digest, code.access_code_id, key.key_id
                    FROM api_keys key
                    JOIN participant_form_access_codes code ON code.enrollment_proposed_key_hash = key.key_hash
                    JOIN participant_collection_acknowledgment ack ON ack.evidence_api_key_id = ?
                    WHERE key.key_id = ?
                """.trimIndent()).use {
                    it.setString(1, second.replay.device.randomDeviceId)
                    it.setObject(2, firstKey.keyId)
                    it.setObject(3, secondKey.keyId)
                    assertEquals(1, it.executeUpdate())
                }
                connection.commit()
            }
        }
        for (device in listOf(first, second)) {
            val usage = TestDataFactory.chronicleUsageEvents(count = 1)
            assertEquals(device.replay.proposedApiKey, submitUsageEnrollment(device.replay).apiKey)
            assertEquals(1, device.mobileApi.uploadAndroidUsageEventDataV4(
                studyId, participantId, device.replay.device.randomDeviceId, usage).acceptedIds.size)
        }
        assertEquals(2, storedUsageEventIds(studyId, participantId).size)
        val third = newUsageEnrollment(studyId, participantId).first
        val refused = assertThrows(RhizomeRetrofitCallException::class.java) { submitUsageEnrollment(third) }
        assertEquals(409, refused.code)
        assertEquals("PARTICIPANT_DEVICE_ALREADY_ENROLLED", mapper.readTree(refused.body).path("code").asText())
    }

    /**
     * An enroll whose invitation another attempt already used gets its own coded 401, not the invalid-credential answer;
     * neither answer mentions a manifest digest (a changed study is the 409 above).
     */
    @Test
    fun anInvitationAnotherAttemptUsedIsAnsweredAsAlreadyUsed() {
        val (studyId, participantId) = registeredParticipant("Invitation used by another attempt")
        val (first, _) = newUsageEnrollment(studyId, participantId)
        assertEquals(first.proposedApiKey, submitUsageEnrollment(first).apiKey)

        val rawKey = UUID.randomUUID().toString().replace("-", "")
        val second = first.copy(enrollmentAttemptId = UUID.randomUUID().toString(),
            proposedApiKey = "ck_${rawKey.take(ApiKeyService.PREFIX_LENGTH)}_$rawKey")
        val used = assertThrows(RhizomeRetrofitCallException::class.java) { submitUsageEnrollment(second) }
        assertEquals(401, used.code)
        assertEquals(EnrollmentAttemptContracts.ENROLLMENT_CODE_ALREADY_USED_CODE, mapper.readTree(used.body).path("code").asText())
        assertEquals(Messages.en("error.enrollment.codeAlreadyUsed"), mapper.readTree(used.body).path("message").asText())
        // The first attempt's own retry still replays its enrollment.
        assertEquals(first.proposedApiKey, submitUsageEnrollment(first).apiKey)

        val unknown = assertThrows(RhizomeRetrofitCallException::class.java) {
            submitUsageEnrollment(second.copy(enrollmentCode = UUID.randomUUID().toString().replace("-", "")))
        }
        assertEquals(401, unknown.code)
        assertEquals(true, mapper.readTree(unknown.body).path("code").isMissingNode)
        assertEquals(false, unknown.body.contains("manifest digest"))
    }
}
