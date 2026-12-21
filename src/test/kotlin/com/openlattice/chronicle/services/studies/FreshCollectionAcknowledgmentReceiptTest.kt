package com.openlattice.chronicle.services.studies

import com.geekbeast.mappers.mappers.ObjectMappers
import com.openlattice.chronicle.collection.AndroidCollectionAcknowledgment
import com.openlattice.chronicle.collection.AndroidFlavour
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.AndroidCollectionSection
import com.openlattice.chronicle.collection.AndroidSourceSetting
import com.openlattice.chronicle.contract.seedCandidate
import com.openlattice.chronicle.controllers.StudyControllerFixture
import com.openlattice.chronicle.controllers.StudyV4Controller
import com.openlattice.chronicle.configuration.JacksonSecurityConfig
import com.openlattice.chronicle.data.ParticipationStatus
import com.openlattice.chronicle.filters.ApiKeyAuthenticationFilter
import com.openlattice.chronicle.services.apikeys.ApiKeyService
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import java.security.MessageDigest
import java.util.HexFormat
import com.openlattice.chronicle.collection.CollectionAcknowledgmentEntry
import com.openlattice.chronicle.collection.CollectionPlatform
import com.openlattice.chronicle.collection.CollectionSettings
import com.openlattice.chronicle.collection.ConsentTrigger
import com.openlattice.chronicle.storage.CollectionHistoryIncomplete
import com.openlattice.chronicle.storage.StorageResolver
import com.openlattice.chronicle.storage.rls.RLSConnectionCustomizer.withAdminContext
import com.openlattice.chronicle.study.StudyFeature
import com.openlattice.chronicle.study.StudySettingType
import com.openlattice.chronicle.study.StudySettings
import com.openlattice.chronicle.util.RandomDeviceIdUtils
import com.openlattice.chronicle.util.tests.TestDataFactory
import com.zaxxer.hikari.HikariDataSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.Test
import org.mockito.Mockito
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.time.OffsetDateTime
import java.time.temporal.ChronoUnit
import java.util.UUID

/** run-fresh.sh supplies a disposable encrypted PG19 instance. */
class FreshCollectionAcknowledgmentReceiptTest {
    private val study = UUID.nameUUIDFromBytes("receipt-study".toByteArray())
    private val device = UUID.nameUUIDFromBytes("receipt-device".toByteArray()).toString()
    private val enrollmentDevice = RandomDeviceIdUtils.deriveRandomDeviceId(study, "fixture", device)
    private val fixtureCredential = "ck_" + "A".repeat(43)
    private val battery = AndroidCollectionSource.BATTERY
    private val lifecycle = AndroidCollectionSource.DEVICE_LIFECYCLE
    private val settings = CollectionSettings.defaults().copy(android = AndroidCollectionSection(
        setOf(battery, lifecycle).associateWith { AndroidSourceSetting(enabled = true, required = false) },
    ))
    private val policy = TestDataFactory.participantPolicy()
    private val authority = CollectionAcknowledgmentAuthority(
        accessCodeId = UUID.nameUUIDFromBytes("receipt-access".toByteArray()),
        apiKeyId = UUID.nameUUIDFromBytes("receipt-api".toByteArray()),
        enrollmentManifestDigest = "ab".repeat(32),
        enrollmentSettingsVersion = settings.settingsVersion,
        enrollmentDisclosureVersion = policy.version,
        enrollmentEnabledSources = settings.android.effectiveEnabledSources(),
        enrollmentRequiredSources = settings.android.effectiveRequiredSources(),
        latestSettingsVersion = settings.settingsVersion,
        immutableDisclosureVersion = policy.version,
        decisionSettingsVersion = settings.settingsVersion,
        decisionEnabledSources = settings.android.effectiveEnabledSources(),
        decisionRequiredSources = settings.android.effectiveRequiredSources(),
        devicePlatform = CollectionPlatform.android,
    )

    private val uploadSources = setOf(battery, lifecycle)

    @Test
    fun firstWriteAndBothRetryPathsReturnTheOriginalProof() {
        val port = System.getenv("STORAGE_FRESH_PORT")
        assumeNotNull(port)
        val generation = requireNotNull(System.getenv("STORAGE_RECEIPT_GENERATION")).toLong()
        HikariDataSource().use { pool ->
            pool.jdbcUrl = "jdbc:postgresql://127.0.0.1:" + port.toInt() + "/chronicle_fresh"
            pool.username = "fresh_owner"
            pool.password = System.getenv("POSTGRES_PASSWORD")
            pool.connectionInitSql = "SET ROLE chronicle_app"
            pool.maximumPoolSize = 1
            if (generation == 1L) pool.connection.use { db -> withAdminContext(db) { publish(db) } }
            val resolver = mock<StorageResolver>()
            whenever(resolver.getPlatformStorage()).thenReturn(pool)
            val run = ReceiptRun(pool, resolver, generation)
            if (generation == 1L) checkUnverifiedDecisionIsNotStored(run)
            assertThrows(ReceiptAuthorityUnavailable::class.java) {
                run.service.recordAcknowledgment(study, "fixture", device, authority.apiKeyId, run.decision)
            }
            val issued = issueBeforeMidnight(run)
            val first = issued.entry
            val sequenceReplay = checkReplays(run, issued)
            checkChangedRetriesRejected(run, first)
            val digest = run.admin { db -> checkStoredRow(db, first) }
            val receipt = requireNotNull(issued.receipt)
            assertEquals(1L, receipt.generation)
            assertTrue(run.active.verify(receipt, sequenceReplay.entry, authority.accessCodeId, authority.apiKeyId, digest))
            val token = checkRecoveryTokens(run, issued)
            val signedLine = listOf(first.id, receipt.signingKeyId, receipt.signature, digest).joinToString("|")
            if (generation == 2L) {
                assertEquals(Files.readString(run.proof.resolve("verified-1")), signedLine)
                checkSecondGeneration(run, first, token)
            }
            Files.writeString(run.proof.resolve("verified-$generation"), signedLine)
        }
    }

    /** The service, the first decision and the activated signer one generation of this test works with. */
    private inner class ReceiptRun(
        val pool: HikariDataSource,
        val resolver: StorageResolver,
        val generation: Long,
    ) {
        val service = ParticipantCollectionAcknowledgmentService(
            resolver,
            authorityLoader = { _, _, _, _, _, _ -> authority },
        )
        val decision = AndroidCollectionAcknowledgment(
            flavour = AndroidFlavour.research,
            acknowledgedSources = settings.android.effectiveEnabledSources(),
            acknowledgedAt = OffsetDateTime.parse("2026-12-14T03:04:05.999999999-03:30:15"),
            settingsVersion = settings.settingsVersion,
            disclosureVersion = policy.version,
            manifestDigest = authority.enrollmentManifestDigest,
        )
        val proof: Path = Path.of(requireNotNull(System.getenv("STORAGE_RECEIPT_PROOF")) {
            "Run tests/security/storage-receipts.sh with the operator fixture"
        })
        val active: CollectionAcknowledgmentSigningBundle = CollectionAcknowledgmentSigningBundle.loadVerified(
            Files.readAllBytes(proof.resolve("activated.json")),
            Files.readString(proof.resolve("activated.sha256")),
            generation,
            UUID.fromString(Files.readString(proof.resolve("activated.id"))),
        )

        fun record(ack: AndroidCollectionAcknowledgment): RecordedAcknowledgment =
            service.recordDecision(study, "fixture", device, authority.apiKeyId, ack, includeRecovery = false) { active }

        fun rejectingSigner(): CollectionAcknowledgmentSigningBundle {
            val rejecting = Mockito.spy(active)
            Mockito.doReturn(false).`when`(rejecting).verify(any(), any(), any(), any(), any())
            return rejecting
        }

        fun <T> admin(block: (Connection) -> T): T = pool.connection.use { db -> withAdminContext(db) { block(db) } }
    }

    private fun checkUnverifiedDecisionIsNotStored(run: ReceiptRun) {
        val rejecting = run.rejectingSigner()
        val failure = assertThrows(IllegalStateException::class.java) {
            run.service.recordDecision(
                study, "fixture", device, authority.apiKeyId, run.decision, includeRecovery = true,
            ) { rejecting }
        }
        assertEquals("The recorded decision could not be verified", failure.message)
        run.admin { db ->
            db.prepareStatement(
                "SELECT 1 FROM participant_collection_acknowledgment WHERE evidence_api_key_id = ?",
            ).use {
                it.setObject(1, authority.apiKeyId)
                it.executeQuery().use { rows -> assertFalse(rows.next()) }
            }
        }
    }

    private fun issueBeforeMidnight(run: ReceiptRun): RecordedAcknowledgment {
        val beforeMidnight = OffsetDateTime.parse("2026-12-14T17:59:59.999999999-06:00")
        return Mockito.mockStatic(OffsetDateTime::class.java, Mockito.CALLS_REAL_METHODS).use { clock ->
            clock.`when`<OffsetDateTime> { OffsetDateTime.now() }.thenReturn(beforeMidnight)
            run.service.recordDecision(
                study, "fixture", device, authority.apiKeyId, run.decision, includeRecovery = true,
            )
        }
    }

    private fun checkReplays(run: ReceiptRun, issued: RecordedAcknowledgment): RecordedAcknowledgment {
        val first = issued.entry
        val enrollmentReplay = run.record(run.decision)
        val sequenceReplay = run.record(run.decision.copy(decisionSeq = requireNotNull(first.decisionSeq)))
        assertEquals(1L, first.decisionSeq)
        assertEquals(run.decision.acknowledgedAt, first.acknowledgedAt)
        assertEquals(OffsetDateTime.parse("2026-12-15T00:00:00Z"), first.recordedAt)
        for (replay in listOf(enrollmentReplay, sequenceReplay)) {
            assertEquals(null, replay.recoveryToken)
            assertEquals(first, replay.entry)
            assertEquals(issued.receipt, replay.receipt)
            assertEquals(requireNotNull(issued.revision).content, requireNotNull(replay.revision).content)
        }
        return sequenceReplay
    }

    private fun checkChangedRetriesRejected(run: ReceiptRun, first: CollectionAcknowledgmentEntry) {
        val decision = run.decision
        for (seq in listOf(null, first.decisionSeq)) {
            val retry = decision.copy(decisionSeq = seq)
            assertThrows(CollectionAcknowledgmentRejectedException::class.java) {
                run.record(retry.copy(acknowledgedAt = decision.acknowledgedAt.minusNanos(1)))
            }
            assertThrows(CollectionAcknowledgmentRejectedException::class.java) {
                run.record(retry.copy(acknowledgedAt = decision.acknowledgedAt.withOffsetSameInstant(java.time.ZoneOffset.UTC)))
            }
        }
    }

    /** Returns the phone's recovery token for decision 1. */
    private fun checkRecoveryTokens(run: ReceiptRun, issued: RecordedAcknowledgment): String {
        val first = issued.entry
        val receipt = requireNotNull(issued.receipt)
        val envelope = run.proof.resolve("phone-proof")
        if (run.generation == 1L) writeGenerationOneEnvelopes(run, issued, envelope)
        val token = Files.readString(envelope)
        for (carried in listOf(token, requireNotNull(issued.recoveryToken))) {
            val recovered = run.active.recovery.open(carried, authority.accessCodeId, authority.apiKeyId)
            assertEquals(first, recovered.entry)
            assertEquals(receipt, recovered.receipt)
            assertEquals(requireNotNull(issued.revision).content, requireNotNull(recovered.revision).content)
        }
        assertThrows(CollectionAcknowledgmentRejectedException::class.java) {
            run.active.recovery.open(token, authority.accessCodeId, UUID.randomUUID())
        }
        assertThrows(CollectionAcknowledgmentRejectedException::class.java) {
            val altered = token.replaceRange(20, 21, if (token[20] == 'A') "B" else "A")
            run.active.recovery.open(altered, authority.accessCodeId, authority.apiKeyId)
        }
        return token
    }

    private fun writeGenerationOneEnvelopes(run: ReceiptRun, issued: RecordedAcknowledgment, envelope: Path) {
        Files.writeString(envelope, requireNotNull(issued.recoveryToken))
        val decline = run.decision.copy(trigger = ConsentTrigger.PARTICIPANT_TOGGLE, decisionSeq = 4L,
            acknowledgedSources = emptySet(), declinedSources = setOf(battery),
            acknowledgedAt = issued.entry.acknowledgedAt.plusSeconds(2))
        val original = run.service.recordDecision(study, "fixture", device, authority.apiKeyId, decline,
            includeRecovery = true) { run.active }
        Files.writeString(run.proof.resolve("decline-envelope"), requireNotNull(original.recoveryToken))
    }

    private fun checkSecondGeneration(run: ReceiptRun, first: CollectionAcknowledgmentEntry, token: String) {
        // Only decision 1 is present. A contiguous prefix must not conceal the missing later decline.
        val recovery = ParticipantCollectionAcknowledgmentService(run.resolver)
        val unissued = CollectionUploadRequest(study, "fixture", enrollmentDevice, Int.MAX_VALUE, 1L, authority.apiKeyId)
        val unavailable = assertThrows(IllegalArgumentException::class.java) {
            recovery.restoreDecision(unissued, token, CollectionPlatform.android) { error("unissued revision") }
        }
        assertTrue(unavailable.message.orEmpty().contains("not issued"))
        restoreOverHttp(run.resolver, recovery, first, token, retryAllowed = false)
        val followUp = checkSignedFollowUps(run)
        val request = CollectionUploadRequest(
            study, "fixture", enrollmentDevice, settings.settingsVersion, 5L, authority.apiKeyId,
        )
        checkPartialDecisionNeedsHistory(run, followUp, request)
        val carried = Files.readString(run.proof.resolve("decline-envelope"))
        val original = run.active.recovery.open(carried, authority.accessCodeId, authority.apiKeyId)
        val missing = original.entry
        assertEquals(setOf(battery), missing.declinedSources)
        val target = request.copy(decisionSeq = 4L)
        checkUnverifiedRestoresRefused(run, recovery, request, target, carried)
        restoreMissingDecision(run, recovery, original, target, carried)
        checkPartialUpload(run, request)
        // The clock passes the study end after the initial check and before the final reply.
        val expired = recovery.restoreDecision(target, carried, CollectionPlatform.android)
        assertEquals(missing, expired.entry)
        assertEquals(null, expired.retryReceiptSha256)
        checkUnsignedDecision(run, followUp)
        checkHardStop(run, recovery, target, carried)
    }

    /** Returns decision 2, the signed follow-up the later checks copy. */
    private fun checkSignedFollowUps(run: ReceiptRun): AndroidCollectionAcknowledgment {
        val followUp = run.decision.copy(trigger = ConsentTrigger.PARTICIPANT_TOGGLE, decisionSeq = 2L,
            acknowledgedAt = run.decision.acknowledgedAt.plusSeconds(1))
        val next = run.record(followUp)
        val signed = requireNotNull(next.receipt)
        assertEquals(2L, signed.generation)
        assertEquals(run.active.signingKeyId, signed.signingKeyId)
        assertTrue(run.active.verify(signed, next.entry, authority.accessCodeId, authority.apiKeyId,
            requireNotNull(next.revision).digestFor(next.entry)))
        assertEquals(signed, run.record(followUp).receipt)

        val third = followUp.copy(decisionSeq = 3L, acknowledgedAt = followUp.acknowledgedAt.plusSeconds(1))
        assertEquals(2L, requireNotNull(run.record(third).receipt).generation)
        return followUp
    }

    private fun checkPartialDecisionNeedsHistory(
        run: ReceiptRun,
        followUp: AndroidCollectionAcknowledgment,
        request: CollectionUploadRequest,
    ) {
        val partial = followUp.copy(decisionSeq = 5L, acknowledgedSources = setOf(lifecycle))
        val before = run.service.withCollectionUploadRecheck(
            request.copy(decisionSeq = 3L), uploadSources, allowPartial = true,
        ) { it }
        assertEquals(uploadSources, before.acceptedSources)
        assertEquals(2L, requireNotNull(run.record(partial).receipt).generation)
        assertThrows(CollectionHistoryIncomplete::class.java) {
            run.service.withCollectionUploadRecheck(request, uploadSources, allowPartial = true) { error("unexpected write") }
        }
    }

    private fun checkUnverifiedRestoresRefused(
        run: ReceiptRun,
        recovery: ParticipantCollectionAcknowledgmentService,
        request: CollectionUploadRequest,
        target: CollectionUploadRequest,
        carried: String,
    ) {
        val active = run.active
        assertThrows(CollectionAcknowledgmentRejectedException::class.java) {
            recovery.restoreDecision(target, carried, CollectionPlatform.ios) { active }
        }
        assertThrows(CollectionAcknowledgmentRejectedException::class.java) {
            recovery.restoreDecision(target, carried, CollectionPlatform.android) { active }
        }
        assertThrows(CollectionAcknowledgmentRejectedException::class.java) {
            recovery.restoreDecision(request, carried, CollectionPlatform.android) { active }
        }
        assertThrows(CollectionDecisionPendingException::class.java) {
            run.service.withCollectionUploadRecheck(target, uploadSources, allowPartial = true) { error("unexpected write") }
        }
        val rejecting = run.rejectingSigner()
        assertThrows(IllegalStateException::class.java) {
            recovery.restoreDecision(target, carried, CollectionPlatform.android) { rejecting }
        }
        assertThrows(CollectionDecisionPendingException::class.java) {
            run.service.withCollectionUploadRecheck(target, uploadSources, allowPartial = true) {
                error("unverified decision persisted")
            }
        }
    }

    private fun restoreMissingDecision(
        run: ReceiptRun,
        recovery: ParticipantCollectionAcknowledgmentService,
        original: RecordedAcknowledgment,
        target: CollectionUploadRequest,
        carried: String,
    ) {
        val missing = original.entry
        // The harness drains the newer decisions before this request. Compare the newly inserted row too.
        restoreOverHttp(run.resolver, recovery, missing, carried, retryAllowed = true)
        val restored = recovery.restoreDecision(target, carried, CollectionPlatform.android)
        assertEquals(missing, restored.entry)
        assertEquals(original.receipt, restored.receipt)
        // The authority drops this retry-history request. Ordinary recovery still succeeds.
        assertEquals(null, restored.retryReceiptSha256)
        run.admin { db ->
            db.prepareStatement(
                "SELECT receipt_provenance, signing_generation FROM participant_collection_acknowledgment WHERE id = ?",
            ).use { sql ->
                sql.setObject(1, missing.id)
                sql.executeQuery().use { row ->
                    assertTrue(row.next())
                    assertEquals(3, row.getInt(1))
                    assertEquals(1L, row.getLong(2))
                    assertFalse(row.next())
                }
            }
        }
    }

    private fun checkPartialUpload(run: ReceiptRun, request: CollectionUploadRequest) {
        val service = run.service
        val result = service.withCollectionUploadRecheck(request, uploadSources, allowPartial = true) { it }
        assertEquals(setOf(lifecycle), result.acceptedSources)
        assertEquals(setOf(battery), result.discardedSources)
        val refusedId = UUID.randomUUID()
        val acceptedId = UUID.randomUUID()
        val outcome = result.receipt(setOf(acceptedId), setOf(refusedId))
        assertEquals(setOf(acceptedId), outcome.acceptedIds)
        assertEquals(refusedId, outcome.discarded.single().id)
        assertEquals("NOT_CONSENTED", outcome.discarded.single().reason)
        for (ambiguous in listOf(request.copy(settingsVersion = null), request.copy(decisionSeq = null),
            request.copy(apiKeyId = null))) {
            assertThrows(CollectionDecisionPendingException::class.java) {
                service.withCollectionUploadRecheck(ambiguous, uploadSources, allowPartial = true) { error("partial write") }
            }
        }
        assertThrows(CollectionHaltedException::class.java) {
            service.withCollectionUploadRecheck(request.copy(participantId = "other"), uploadSources, allowPartial = true) {
                error("wrong participant")
            }
        }
        val replay = service.withCollectionUploadRecheck(
            request.copy(decisionSeq = 3L), uploadSources, allowPartial = true,
        ) { it }
        assertEquals(uploadSources, replay.acceptedSources)
    }

    private fun checkUnsignedDecision(run: ReceiptRun, followUp: AndroidCollectionAcknowledgment) {
        val unsigned = followUp.copy(decisionSeq = 6L, acknowledgedAt = followUp.acknowledgedAt.plusSeconds(1))
        fun recordUnsigned() = run.service.recordDecision(
            study, "fixture", device, authority.apiKeyId, unsigned, includeRecovery = false, provider = null,
        ).entry
        val stored = recordUnsigned()
        assertThrows(ReceiptAuthorityUnavailable::class.java) { run.record(unsigned) }
        assertEquals(stored, recordUnsigned())
    }

    private fun checkHardStop(
        run: ReceiptRun,
        recovery: ParticipantCollectionAcknowledgmentService,
        target: CollectionUploadRequest,
        carried: String,
    ) {
        run.admin { db ->
            db.prepareStatement(
                "UPDATE study_participants SET participation_status='NOT_ENROLLED' " +
                    "WHERE study_id=? AND participant_id='fixture'",
            ).use {
                it.setObject(1, study)
                assertEquals(1, it.executeUpdate())
            }
        }
        assertThrows(com.openlattice.chronicle.exceptions.CollectionUnavailableException::class.java) {
            recovery.restoreDecision(target, carried, CollectionPlatform.android) { error("signer requested after hard stop") }
        }
    }

    // The real key lookup, route, enrollment lock and receipt socket run against the disposable database.
    // Only the preflight study/datasource cache reads are stubbed. The transaction rechecks live enrollment.
    private fun restoreOverHttp(
        resolver: StorageResolver,
        recovery: ParticipantCollectionAcknowledgmentService,
        missing: CollectionAcknowledgmentEntry,
        carried: String,
        retryAllowed: Boolean,
    ) {
        val fixture = object : StudyControllerFixture(recovery) {
            fun postProof() {
                setUp()
                whenever(studyService.getStudyId(study)).thenReturn(study)
                whenever(enrollmentManager.getDeviceParticipationStatus(study, "fixture")).thenReturn(ParticipationStatus.ENROLLED)
                whenever(enrollmentManager.isKnownDatasource(study, "fixture", enrollmentDevice)).thenReturn(true)
                val keys = ApiKeyService(resolver, idGenerationService, auditingManager)
                val mapper = JacksonSecurityConfig().secureObjectMapper()
                AnnotationConfigApplicationContext().use { context ->
                    context.beanFactory.registerSingleton("studyController", controller)
                    context.register(StudyV4Controller::class.java)
                    context.refresh()
                    val mvc = MockMvcBuilders.standaloneSetup(context.getBean(StudyV4Controller::class.java))
                        .setMessageConverters(MappingJackson2HttpMessageConverter(mapper))
                        .addFilters<org.springframework.test.web.servlet.setup.StandaloneMockMvcBuilder>(
                            ApiKeyAuthenticationFilter(keys, authorizationManager),
                        ).build()
                    SecurityContextHolder.clearContext()
                    val body = mapOf("settingsVersion" to missing.settingsVersion,
                        "decisionSeq" to missing.decisionSeq, "receipt" to carried)
                    val response = mvc.perform(post("/chronicle/v4/study/$study/participant/fixture/android/collection-ack")
                        .contextPath("/chronicle").contentType("application/json")
                        .header("X-Api-Key", fixtureCredential)
                        .header("X-Chronicle-Random-Device-Id", device)
                        .header("X-Chronicle-Decision-Receipt", "restore-v1")
                        .content(mapper.writeValueAsBytes(body))).andReturn().response
                    assertEquals(200, response.status)
                    val reply = mapper.readTree(response.contentAsByteArray)
                    assertEquals("Restored collection acknowledgment ${missing.id}", reply.required("msg").asText())
                    assertEquals(missing.settingsVersion, reply.required("settingsVersion").asInt())
                    assertEquals(missing.decisionSeq, reply.required("decisionSeq").asLong())
                    assertFalse(reply.has("receipt"))
                    if (retryAllowed) {
                        val digest = MessageDigest.getInstance("SHA-256").digest(carried.toByteArray(Charsets.UTF_8))
                        assertEquals(HexFormat.of().formatHex(digest), reply.required("retryReceiptSha256").asText())
                    } else {
                        assertFalse(reply.has("retryReceiptSha256"))
                    }
                }
            }
        }
        try { fixture.postProof() } finally { SecurityContextHolder.clearContext() }
    }

    private fun publish(db: Connection) {
        val configuration = StudySettings(mapOf(StudySettingType.DataCollection to settings, StudySettingType.ParticipantPolicy to policy))
        val oversized = assertThrows(java.sql.SQLException::class.java) {
            db.prepareStatement("""
                INSERT INTO studies (study_id, title, settings, modules)
                VALUES (?, 'Oversized revision', ?::jsonb, jsonb_build_object('module', repeat('x', 6291456)))
            """.trimIndent()).use { sql ->
                sql.setObject(1, study)
                sql.setString(2, ObjectMappers.getJsonMapper().writeValueAsString(configuration))
                sql.executeUpdate()
            }
        }
        assertEquals("23514", oversized.sqlState)
        assertTrue(oversized.message.orEmpty().contains("study_receipt_size"))
        db.prepareStatement("""
            INSERT INTO studies (study_id, title, settings, modules)
            VALUES (?, 'Receipt parity', ?::jsonb, jsonb_build_object(?::text, '{}'::jsonb))
        """.trimIndent()).use { sql ->
            sql.setObject(1, study)
            sql.setString(2, ObjectMappers.getJsonMapper().writeValueAsString(configuration))
            sql.setString(3, StudyFeature.CHRONICLE_DATA_COLLECTION.name)
            assertEquals(1, sql.executeUpdate())
        }
        db.prepareStatement("""
            INSERT INTO study_participants (study_id, participant_id, candidate_id, participation_status)
            VALUES (?, 'fixture', ?, 'ENROLLED')
        """.trimIndent()).use { sql ->
            sql.setObject(1, study)
            sql.setObject(2, seedCandidate(db))
            assertEquals(1, sql.executeUpdate())
        }
        db.prepareStatement("""
            INSERT INTO api_keys (key_id, study_id, key_hash, key_prefix, name, scope, created_by, expires_at, participant_id, random_device_id)
            VALUES (?, ?, ?, 'test', 'receipt fixture', 'WRITE', 'fixture', now() + interval '1 day', 'fixture', ?)
        """.trimIndent()).use { sql ->
            sql.setObject(1, authority.apiKeyId)
            sql.setObject(2, study)
            sql.setString(3, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(fixtureCredential.toByteArray())))
            sql.setObject(4, enrollmentDevice)
            assertEquals(1, sql.executeUpdate())
        }
    }

    private fun checkStoredRow(db: Connection, first: CollectionAcknowledgmentEntry): String {
        db.prepareStatement("""
            SELECT received_at, acknowledged_at, acknowledged_ns, acknowledged_offset_seconds, id, evidence_access_code_id
            FROM participant_collection_acknowledgment WHERE evidence_api_key_id = ?
        """.trimIndent()).use { sql ->
            sql.setObject(1, authority.apiKeyId)
            sql.executeQuery().use { rows ->
                assertTrue(rows.next())
                assertEquals(first.id, rows.getObject("id", UUID::class.java))
                assertEquals(authority.accessCodeId, rows.getObject("evidence_access_code_id", UUID::class.java))
                assertEquals(first.recordedAt, rows.getObject("received_at", OffsetDateTime::class.java))
                assertEquals(first.acknowledgedAt.toInstant().truncatedTo(ChronoUnit.MICROS),
                    rows.getObject("acknowledged_at", OffsetDateTime::class.java).toInstant())
                assertEquals(999, rows.getInt("acknowledged_ns"))
                assertEquals(first.acknowledgedAt.offset.totalSeconds, rows.getInt("acknowledged_offset_seconds"))
                assertFalse(rows.next())
            }
        }
        return PublishedCollectionRevision.load(db, first).digestFor(first)
    }
}
