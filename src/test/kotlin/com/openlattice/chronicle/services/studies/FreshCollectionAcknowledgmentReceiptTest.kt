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
            val service = ParticipantCollectionAcknowledgmentService(resolver, authorityLoader = { _, _, _, _, _, _ -> authority })
            val decision = AndroidCollectionAcknowledgment(
                flavour = AndroidFlavour.research,
                acknowledgedSources = settings.android.effectiveEnabledSources(),
                acknowledgedAt = OffsetDateTime.parse("2026-12-14T03:04:05.999999999-03:30:15"),
                settingsVersion = settings.settingsVersion,
                disclosureVersion = policy.version,
                manifestDigest = authority.enrollmentManifestDigest,
            )
            val proof = Path.of(requireNotNull(System.getenv("STORAGE_RECEIPT_PROOF")) {
                "Run tests/security/storage-receipts.sh with the operator fixture"
            })
            val active = CollectionAcknowledgmentSigningBundle.loadVerified(
                Files.readAllBytes(proof.resolve("activated.json")),
                Files.readString(proof.resolve("activated.sha256")),
                generation,
                UUID.fromString(Files.readString(proof.resolve("activated.id"))),
            )
            fun record(ack: AndroidCollectionAcknowledgment) =
                service.recordDecision(study, "fixture", device, authority.apiKeyId, ack, includeRecovery = false) { active }

            if (generation == 1L) {
                val rejecting = Mockito.spy(active)
                Mockito.doReturn(false).`when`(rejecting).verify(any(), any(), any(), any(), any())
                val failure = assertThrows(IllegalStateException::class.java) {
                    service.recordDecision(study, "fixture", device, authority.apiKeyId, decision, includeRecovery = true) { rejecting }
                }
                assertEquals("The recorded decision could not be verified", failure.message)
                pool.connection.use { db -> withAdminContext(db) {
                    db.prepareStatement("SELECT 1 FROM participant_collection_acknowledgment WHERE evidence_api_key_id = ?").use {
                        it.setObject(1, authority.apiKeyId)
                        it.executeQuery().use { rows -> assertFalse(rows.next()) }
                    }
                } }
            }
            assertThrows(ReceiptAuthorityUnavailable::class.java) {
                service.recordAcknowledgment(study, "fixture", device, authority.apiKeyId, decision)
            }
            val beforeMidnight = OffsetDateTime.parse("2026-12-14T17:59:59.999999999-06:00")
            val issued = Mockito.mockStatic(OffsetDateTime::class.java, Mockito.CALLS_REAL_METHODS).use { clock ->
                clock.`when`<OffsetDateTime> { OffsetDateTime.now() }.thenReturn(beforeMidnight)
                service.recordDecision(study, "fixture", device, authority.apiKeyId, decision, includeRecovery = true)
            }
            val first = issued.entry
            val enrollmentReplay = record(decision)
            val sequenceReplay = record(decision.copy(decisionSeq = requireNotNull(first.decisionSeq)))
            assertEquals(1L, first.decisionSeq)
            assertEquals(decision.acknowledgedAt, first.acknowledgedAt)
            assertEquals(OffsetDateTime.parse("2026-12-15T00:00:00Z"), first.recordedAt)
            for (replay in listOf(enrollmentReplay, sequenceReplay)) {
                assertEquals(null, replay.recoveryToken)
                assertEquals(first, replay.entry)
                assertEquals(issued.receipt, replay.receipt)
                assertEquals(requireNotNull(issued.revision).content, requireNotNull(replay.revision).content)
            }
            for (seq in listOf(null, first.decisionSeq)) {
                val retry = decision.copy(decisionSeq = seq)
                assertThrows(CollectionAcknowledgmentRejectedException::class.java) {
                    record(retry.copy(acknowledgedAt = decision.acknowledgedAt.minusNanos(1)))
                }
                assertThrows(CollectionAcknowledgmentRejectedException::class.java) {
                    record(retry.copy(acknowledgedAt = decision.acknowledgedAt.withOffsetSameInstant(java.time.ZoneOffset.UTC)))
                }
            }
            val digest = pool.connection.use { db -> withAdminContext(db) { checkStoredRow(db, first) } }
            val receipt = requireNotNull(issued.receipt)
            assertEquals(1L, receipt.generation)
            assertTrue(active.verify(receipt, sequenceReplay.entry, authority.accessCodeId, authority.apiKeyId, digest))
            val envelope = proof.resolve("phone-proof")
            if (generation == 1L) {
                Files.writeString(envelope, requireNotNull(issued.recoveryToken))
                val decline = decision.copy(trigger = ConsentTrigger.PARTICIPANT_TOGGLE, decisionSeq = 4L,
                    acknowledgedSources = emptySet(), declinedSources = setOf(battery),
                    acknowledgedAt = first.acknowledgedAt.plusSeconds(2))
                val original = service.recordDecision(study, "fixture", device, authority.apiKeyId, decline,
                    includeRecovery = true) { active }
                Files.writeString(proof.resolve("decline-envelope"), requireNotNull(original.recoveryToken))
            }
            val token = Files.readString(envelope)
            for (carried in listOf(token, requireNotNull(issued.recoveryToken))) {
                val recovered = active.recovery.open(carried, authority.accessCodeId, authority.apiKeyId)
                assertEquals(first, recovered.entry)
                assertEquals(receipt, recovered.receipt)
                assertEquals(requireNotNull(issued.revision).content, requireNotNull(recovered.revision).content)
            }
            assertThrows(CollectionAcknowledgmentRejectedException::class.java) {
                active.recovery.open(token, authority.accessCodeId, UUID.randomUUID())
            }
            assertThrows(CollectionAcknowledgmentRejectedException::class.java) {
                val altered = token.replaceRange(20, 21, if (token[20] == 'A') "B" else "A")
                active.recovery.open(altered, authority.accessCodeId, authority.apiKeyId)
            }
            val evidence = listOf(first.id, receipt.signingKeyId, receipt.signature, digest).joinToString("|")
            if (generation == 2L) {
                assertEquals(Files.readString(proof.resolve("verified-1")), evidence)
                // Only decision 1 is present. A contiguous prefix must not conceal the missing later decline.
                val recovery = ParticipantCollectionAcknowledgmentService(resolver)
                val unissued = CollectionUploadRequest(study, "fixture", enrollmentDevice, Int.MAX_VALUE, 1L, authority.apiKeyId)
                val unavailable = assertThrows(IllegalArgumentException::class.java) {
                    recovery.restoreDecision(unissued, token, CollectionPlatform.android) { error("unissued revision") }
                }
                assertTrue(unavailable.message.orEmpty().contains("not issued"))
                restoreOverHttp(resolver, recovery, first, token, retryAllowed = false)
                val followUp = decision.copy(trigger = ConsentTrigger.PARTICIPANT_TOGGLE, decisionSeq = 2L,
                    acknowledgedAt = decision.acknowledgedAt.plusSeconds(1))
                val next = record(followUp)
                val signed = requireNotNull(next.receipt)
                assertEquals(2L, signed.generation)
                assertEquals(active.signingKeyId, signed.signingKeyId)
                assertTrue(active.verify(signed, next.entry, authority.accessCodeId, authority.apiKeyId,
                    requireNotNull(next.revision).digestFor(next.entry)))
                assertEquals(signed, record(followUp).receipt)

                val third = followUp.copy(decisionSeq = 3L, acknowledgedAt = followUp.acknowledgedAt.plusSeconds(1))
                assertEquals(2L, requireNotNull(record(third).receipt).generation)

                val partial = followUp.copy(decisionSeq = 5L, acknowledgedSources = setOf(lifecycle))
                val request = CollectionUploadRequest(study, "fixture", enrollmentDevice, settings.settingsVersion, 5L, authority.apiKeyId)
                val sources = setOf(battery, lifecycle)
                val before = service.withCollectionUploadRecheck(request.copy(decisionSeq = 3L), sources, allowPartial = true) { it }
                assertEquals(sources, before.acceptedSources)
                assertEquals(2L, requireNotNull(record(partial).receipt).generation)
                assertThrows(CollectionHistoryIncomplete::class.java) {
                    service.withCollectionUploadRecheck(request, sources, allowPartial = true) { error("unexpected write") }
                }
                val carried = Files.readString(proof.resolve("decline-envelope"))
                val original = active.recovery.open(carried, authority.accessCodeId, authority.apiKeyId)
                val missing = original.entry
                assertEquals(setOf(battery), missing.declinedSources)
                val target = request.copy(decisionSeq = 4L)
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
                    service.withCollectionUploadRecheck(target, sources, allowPartial = true) { error("unexpected write") }
                }
                val rejecting = Mockito.spy(active)
                Mockito.doReturn(false).`when`(rejecting).verify(any(), any(), any(), any(), any())
                assertThrows(IllegalStateException::class.java) {
                    recovery.restoreDecision(target, carried, CollectionPlatform.android) { rejecting }
                }
                assertThrows(CollectionDecisionPendingException::class.java) {
                    service.withCollectionUploadRecheck(target, sources, allowPartial = true) { error("unverified decision persisted") }
                }
                // The harness drains the newer decisions before this request. Compare the newly inserted row too.
                restoreOverHttp(resolver, recovery, missing, carried, retryAllowed = true)
                run {
                    val restored = recovery.restoreDecision(target, carried, CollectionPlatform.android)
                    assertEquals(missing, restored.entry)
                    assertEquals(original.receipt, restored.receipt)
                    // The authority drops this retry-history request. Ordinary recovery still succeeds.
                    assertEquals(null, restored.retryReceiptSha256)
                }
                pool.connection.use { db -> withAdminContext(db) {
                    db.prepareStatement("SELECT receipt_provenance, signing_generation FROM participant_collection_acknowledgment WHERE id = ?").use { sql ->
                        sql.setObject(1, missing.id)
                        sql.executeQuery().use { row ->
                            assertTrue(row.next())
                            assertEquals(3, row.getInt(1))
                            assertEquals(1L, row.getLong(2))
                            assertFalse(row.next())
                        }
                    }
                } }
                val result = service.withCollectionUploadRecheck(request, sources, allowPartial = true) { it }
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
                        service.withCollectionUploadRecheck(ambiguous, sources, allowPartial = true) { error("partial write") }
                    }
                }
                assertThrows(CollectionHaltedException::class.java) {
                    service.withCollectionUploadRecheck(request.copy(participantId = "other"), sources, allowPartial = true) {
                        error("wrong participant")
                    }
                }
                val replay = service.withCollectionUploadRecheck(request.copy(decisionSeq = 3L), sources, allowPartial = true) { it }
                assertEquals(sources, replay.acceptedSources)
                // The clock passes the study end after the initial check and before the final reply.
                val expired = recovery.restoreDecision(target, carried, CollectionPlatform.android)
                assertEquals(missing, expired.entry)
                assertEquals(null, expired.retryReceiptSha256)
                val unsigned = followUp.copy(decisionSeq = 6L, acknowledgedAt = followUp.acknowledgedAt.plusSeconds(1))
                val stored = service.recordDecision(study, "fixture", device, authority.apiKeyId, unsigned, includeRecovery = false, provider = null).entry
                assertThrows(ReceiptAuthorityUnavailable::class.java) { record(unsigned) }
                assertEquals(stored, service.recordDecision(study, "fixture", device, authority.apiKeyId, unsigned, includeRecovery = false, provider = null).entry)

                pool.connection.use { db -> withAdminContext(db) {
                    db.prepareStatement("UPDATE study_participants SET participation_status='NOT_ENROLLED' WHERE study_id=? AND participant_id='fixture'").use {
                        it.setObject(1, study)
                        assertEquals(1, it.executeUpdate())
                    }
                } }
                assertThrows(com.openlattice.chronicle.exceptions.CollectionUnavailableException::class.java) {
                    recovery.restoreDecision(target, carried, CollectionPlatform.android) { error("signer requested after hard stop") }
                }
            }
            Files.writeString(proof.resolve("verified-$generation"), evidence)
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
