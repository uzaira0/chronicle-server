package com.openlattice.chronicle.services.delete

import com.codahale.metrics.MetricRegistry
import com.codahale.metrics.health.HealthCheckRegistry
import com.geekbeast.configuration.postgres.PostgresConfiguration
import com.geekbeast.jdbc.DataSourceManager
import com.openlattice.chronicle.collection.AndroidCollectionSource.BATTERY
import com.openlattice.chronicle.collection.CollectionAcknowledgmentEntry
import com.openlattice.chronicle.collection.CollectionPlatform
import com.openlattice.chronicle.collection.ConsentTrigger
import com.openlattice.chronicle.configuration.ChronicleStorageConfiguration
import com.openlattice.chronicle.contract.ChronicleContractTestSchema
import com.openlattice.chronicle.data.PurgeCutoff
import com.openlattice.chronicle.services.enrollment.currentPurgeCutoff
import com.openlattice.chronicle.services.studies.CollectionAcknowledgmentReceipt
import com.openlattice.chronicle.storage.StorageLayout
import com.openlattice.chronicle.storage.StorageResolver
import com.openlattice.chronicle.storage.withTransaction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.Test
import org.mockito.Mockito
import java.security.KeyPairGenerator
import java.sql.Connection
import java.sql.SQLException
import java.time.OffsetDateTime
import java.time.temporal.ChronoUnit
import java.util.Base64
import java.util.Properties
import java.util.UUID

/** An empty disposable V17 or fresh PG19 fixture. Use run-fresh.sh --checkpoint for encrypted PG19. */
internal class RestoreStorageLayoutTest {
    @Test fun checkpointRoundTrip() {
        val fresh = System.getenv("RESTORE_FRESH_PORT")
        val port = fresh ?: System.getenv("RESTORE_LAYOUT_PORT")
        val database = if (fresh == null) "chronicle_restore_layout" else "chronicle_fresh"
        assumeNotNull(port)
        fun configuration(user: String, password: String) = PostgresConfiguration(Properties().apply {
            setProperty("jdbcUrl", "jdbc:postgresql://127.0.0.1:${port.toInt()}/$database")
            setProperty("username", user)
            setProperty("password", password)
            setProperty("maximumPoolSize", "2")
        }, initializeTables = false, initializeIndices = false)
        val config = ChronicleStorageConfiguration()
        val pools = mapOf(
            config.bootstrapStorage to configuration(if (fresh == null) "testuser" else "fresh_owner", System.getenv("POSTGRES_PASSWORD")),
            config.platformStorage to configuration(ChronicleContractTestSchema.RUNTIME_USERNAME,
                if (fresh == null) ChronicleContractTestSchema.RUNTIME_PASSWORD else System.getenv("RESTORE_TEST_PASSWORD")),
        )
        DataSourceManager(pools, HealthCheckRegistry(), MetricRegistry()).use { manager ->
            val storage = StorageResolver(manager, config)
            val reconciler = RestoreContinuityReconciler(storage, Mockito.mock(DataDeletionOrchestrator::class.java))
            storage.getBootstrapStorage().connection.use { db ->
                val modern = StorageLayout.isModern(db)
                if (fresh != null) {
                    check(modern)
                    db.createStatement().use { stmt ->
                        stmt.executeQuery("SELECT pg_tde_is_encrypted('public.participant_purge_cutoffs'::regclass)").use {
                            check(it.next() && it.getBoolean(1))
                        }
                    }
                }
                val cutoff = if (modern) "cutoff_at" else "cutoff"
                val recorded = if (modern) "received_at" else "recorded_at"
                val withdrawn = if (modern) "is_already_withdrawn" else "already_withdrawn"
                val revoked = if (modern) "is_revoked" else "revoked"
                db.createStatement().use { sql ->
                    fun value(query: String) = sql.executeQuery(query).use { check(it.next()); it.getString(1) }
                    for (table in listOf("studies", "candidates", "api_keys", "participant_purge_cutoffs",
                        "participant_collection_acknowledgment", "mobile_withdrawal_requests", "data_deletion_operations")) {
                        check(value("SELECT count(*) FROM public.$table") == "0")
                    }
                    sql.execute("""
                        INSERT INTO studies (study_id, title) VALUES (gen_random_uuid(), 'Restore test');
                        INSERT INTO candidates (candidate_id) VALUES (gen_random_uuid());
                        INSERT INTO study_participants (study_id, participant_id, candidate_id, participation_status)
                        SELECT study_id, 'fixture', candidate_id, 'ENROLLED' FROM studies CROSS JOIN candidates;
                        INSERT INTO api_keys (key_id, study_id, key_hash, key_prefix, name, scope, created_by,
                                              expires_at, $revoked, participant_id, random_device_id)
                        SELECT gen_random_uuid(), study_id, 'hash', 'prefix', 'test', 'MOBILE', 'fixture',
                               now() + interval '1 day', true, 'fixture', gen_random_uuid() FROM studies;
                        INSERT INTO mobile_withdrawal_requests
                            (request_id, api_key_id, study_id, participant_id, random_device_id, $withdrawn)
                        SELECT gen_random_uuid(), key_id, study_id, participant_id, random_device_id, true FROM api_keys;
                        UPDATE study_participants SET participation_status = 'NOT_ENROLLED';
                        INSERT INTO participant_purge_cutoffs (study_id, participant_block_token, $cutoff)
                        SELECT study_id, chronicle_participant_block_token(study_id,'fixture'), '2026-01-01Z' FROM studies;
                        INSERT INTO participant_collection_acknowledgment
                            (id, study_id, participant_id, source_random_device_id, acknowledged_modules, acknowledged_at,
                             $recorded, platform, build, decision_seq ${if (modern) ", receipt_provenance" else ""})
                        SELECT gen_random_uuid(), study_id, 'fixture', random_device_id, '[]', '2026-01-01Z',
                               '2026-01-02Z','android','research',1 ${if (modern) ", 1" else ""} FROM api_keys
                    """)
                    if (fresh != null) db.withTransaction(rollbackOnSuccess = true) { checkPurgeBinding(db) }
                    val operation = "00000000-0000-4000-8000-000000000001"
                    val signingKey = "00000000-0000-4000-8000-000000000002"
                    if (modern) {
                        sql.execute("""
                            UPDATE participant_purge_cutoffs SET erasure_operation_id = '$operation';
                            INSERT INTO data_collection_settings_revisions
                                (study_id, settings_version, setting, receipt_provenance, signing_key_id, issued_at)
                            SELECT study_id, 1, '{"settingsVersion":1}', 2, '$signingKey', '2026-01-02Z' FROM studies
                        """)
                    }
                    val verifyRestored = if (fresh != null) insertSignedDecision(db, UUID.fromString(signingKey)) else null
                    sql.execute(restoreResource("restore-checkpoint-capture.sql"))
                    db.withTransaction(rollbackOnSuccess = true) {
                        if (verifyRestored != null) sql.execute("SET LOCAL bytea_output = 'escape'")
                        sql.execute(restoreResource("restore-checkpoint-verify.sql"))
                    }
                    if (verifyRestored != null) checkProofProjection(db, RestoreCheckpointRepository(storage.getBootstrapStorage(), 9))
                    val schema = "chronicle_restore_continuity"
                    val version = if (modern) "9" else "8"
                    assertEquals(version, value("SELECT contract_version FROM $schema.checkpoint"))
                    if (modern) {
                        val ledger = "data_collection_settings_revisions"
                        val proofChanges = if (verifyRestored == null) emptyList() else listOf(
                            "participant_collection_acknowledgment SET signing_generation = 3 WHERE decision_seq = 2",
                            "participant_collection_acknowledgment SET receipt_signature = gen_random_bytes(64) WHERE decision_seq = 2",
                        )
                        for (change in listOf(
                            "participant_purge_cutoffs SET erasure_operation_id = NULL",
                            "$ledger SET signing_key_id = gen_random_uuid()",
                            "$ledger SET receipt_provenance = 1",
                            "checkpoint SET contract_version = 8",
                        ) + proofChanges) {
                            db.withTransaction(rollbackOnSuccess = true) {
                                sql.execute("UPDATE $schema.$change")
                                assertEquals("true", value("""
                                    ${restoreResource("restore-continuity-digest.sql")}
                                    SELECT (value IS DISTINCT FROM checkpoint_sha256)::text FROM digest, $schema.checkpoint
                                """))
                                assertThrows(SQLException::class.java) {
                                    sql.execute(restoreResource("restore-checkpoint-verify.sql"))
                                }
                            }
                        }
                        sql.execute("UPDATE $ledger SET signing_key_id = gen_random_uuid()")
                        assertThrows(IllegalStateException::class.java) { reconciler.reconcile() }
                        sql.execute("DELETE FROM $ledger")
                        sql.execute("UPDATE participant_purge_cutoffs SET erasure_operation_id = gen_random_uuid()")
                        assertThrows(IllegalStateException::class.java) { reconciler.reconcile() }
                    }
                    assertEquals(if (modern) "pg19-1" else "17", value("SELECT source_schema_version FROM $schema.checkpoint"))
                    db.withTransaction(rollbackOnSuccess = true) {
                        sql.execute("UPDATE $schema.participant_token_key SET key_bytes = gen_random_bytes(32)")
                        assertThrows(SQLException::class.java) {
                            sql.execute(restoreResource("restore-token-key-continuity.sql"))
                        }
                    }
                    sql.execute("""
                        DELETE FROM participant_purge_cutoffs;
                        DELETE FROM participant_collection_acknowledgment;
                        UPDATE api_keys SET $revoked = false;
                    """)
                    assertThrows(SQLException::class.java) { sql.execute(restoreResource("restore-checkpoint-verify.sql")) }
                    if (verifyRestored != null) {
                        for (change in listOf(
                            "study_id = gen_random_uuid()",
                            "participant_id = 'other'",
                            "payload = jsonb_build_object('signature_sha256', repeat('0', 64))",
                        )) {
                            db.withTransaction(rollbackOnSuccess = true) {
                                assertEquals(1, sql.executeUpdate("UPDATE consent_recovery_outbox SET $change WHERE kind = 'DECISION'"))
                                val conflict = assertThrows(SQLException::class.java) {
                                    sql.execute("""
                                        INSERT INTO participant_collection_acknowledgment
                                        SELECT * FROM $schema.participant_collection_acknowledgment WHERE decision_seq = 2
                                    """)
                                }
                                assertEquals("23505", conflict.sqlState)
                            }
                        }
                    }
                    assertEquals(1L, reconciler.reconcile()?.withdrawalReceiptCount)
                    assertNull(reconciler.reconcile())
                    assertEquals(version, value("SELECT contract_version FROM restore_continuity_reconciliations"))
                    assertEquals("1", value("SELECT count(*) FROM api_keys WHERE $revoked"))
                    assertEquals("1", value("SELECT count(*) FROM participant_purge_cutoffs WHERE $cutoff = '2026-01-01Z'"))
                    assertEquals("1", value("SELECT count(*) FROM participant_collection_acknowledgment WHERE $recorded = '2026-01-02Z'"))
                    if (modern) {
                        verifyRestored?.invoke()
                        assertEquals("1", value("SELECT receipt_provenance FROM participant_collection_acknowledgment WHERE $recorded = '2026-01-02Z'"))
                        assertEquals(operation, value("SELECT erasure_operation_id FROM participant_purge_cutoffs"))
                        assertEquals(signingKey, value("""
                            SELECT signing_key_id FROM data_collection_settings_revisions
                            WHERE receipt_provenance = 2 AND issued_at = '2026-01-02Z'
                        """))
                        if (fresh != null) return
                        // Emulate V17 without manufacturing links or signatures for old rows.
                        sql.execute("""
                            UPDATE studies SET settings = '{}'::jsonb;
                            DELETE FROM data_collection_settings_revisions;
                            UPDATE participant_purge_cutoffs SET erasure_operation_id = NULL
                        """)
                        sql.execute(restoreResource("restore-checkpoint-capture.sql"))
                        sql.execute("""
                            ALTER TABLE $schema.participant_collection_acknowledgment
                                DROP COLUMN acknowledged_ns, DROP COLUMN acknowledged_offset_seconds,
                                DROP COLUMN receipt_provenance, DROP COLUMN signing_key_id;
                            ALTER TABLE $schema.participant_purge_cutoffs DROP COLUMN erasure_operation_id;
                            ALTER TABLE $schema.data_collection_settings_revisions
                                DROP COLUMN receipt_provenance, DROP COLUMN signing_key_id;
                            UPDATE $schema.checkpoint SET source_schema_version = '17', contract_version = 8;
                            UPDATE $schema.checkpoint SET
                                checkpoint_sha256 = (${restoreResource("restore-continuity-digest.sql")} SELECT value FROM digest);
                            DELETE FROM participant_collection_acknowledgment
                        """)
                        assertEquals(1L, reconciler.reconcile()?.withdrawalReceiptCount)
                        assertNull(value("SELECT erasure_operation_id FROM participant_purge_cutoffs"))
                        assertEquals("1", value("SELECT count(*) FROM restore_continuity_reconciliations WHERE contract_version=8"))
                        assertEquals("1", value("""
                            SELECT count(*) FROM participant_collection_acknowledgment WHERE received_at = '2026-01-02Z'
                                AND receipt_provenance = 1 AND signing_key_id IS NULL
                                AND acknowledged_ns IS NULL AND acknowledged_offset_seconds IS NULL
                        """))
                    }
                }
            }
        }
    }

    private fun checkPurgeBinding(db: Connection) = db.createStatement().use { sql ->
        val (study, key) = sql.executeQuery("SELECT study_id, key_id FROM api_keys").use {
            check(it.next())
            it.getObject(1, UUID::class.java) to it.getObject(2, UUID::class.java)
        }
        val cutoff = OffsetDateTime.parse("2026-01-02T00:00:00.123456Z")
        fun purge(at: OffsetDateTime): UUID {
            val id = UUID.randomUUID()
            sql.execute("""
                INSERT INTO data_deletion_operations(operation_id,study_id,participant_id,mode,status,requested_by,
                    idempotency_key,registry_version,started_at,worker_lease_token,worker_lease_expires_at)
                VALUES ('$id','$study','fixture','COLLECTED_DATA_PURGE','ERASING','fixture',gen_random_uuid(),
                        1,'$at',gen_random_uuid(),now()+interval '30 minutes')
            """)
            recordPurgeCutoff(db, id)
            return id
        }
        fun current() = currentPurgeCutoff(db, study, "fixture", key)
        sql.execute("UPDATE api_keys SET is_revoked=false")
        assertNull(current()) // The fixture initially has a cutoff without an operation.
        fun acknowledge(id: UUID) {
            assertEquals(1, sql.executeUpdate("""
                UPDATE consent_recovery_outbox SET durable_at=clock_timestamp()
                WHERE kind='ERASURE' AND event_id='$id' AND durable_at IS NULL
            """))
        }
        val first = purge(cutoff)
        assertNull(current())
        acknowledge(first)
        assertEquals(PurgeCutoff(first, cutoff), current())
        recordPurgeCutoff(db, first)
        assertThrows(IllegalStateException::class.java) { purge(cutoff) }
        purge(cutoff.minusSeconds(1))
        assertEquals(PurgeCutoff(first, cutoff), current())
        val later = cutoff.plusNanos(1000)
        val next = purge(later)
        recordPurgeCutoff(db, first)
        assertNull(current()) // The durable older event cannot authorize the newer cutoff.
        acknowledge(next)
        assertEquals(PurgeCutoff(next, later), current())
        sql.execute("""
            UPDATE data_deletion_operations SET status='COMPLETED', participant_id=NULL, completed_at=now(),
                worker_lease_token=NULL, worker_lease_expires_at=NULL WHERE operation_id='$next'
        """)
        assertEquals(PurgeCutoff(next, later), current())
        val prior = db.setSavepoint()
        sql.execute("UPDATE consent_recovery_outbox SET participant_id='other' WHERE event_id='$next'")
        assertNull(current())
        db.rollback(prior)
        sql.execute("UPDATE consent_recovery_outbox SET durable_at=NULL WHERE event_id='$next'")
        assertNull(current()) // A restored operation must regain independent confirmation.
        acknowledge(next)
        assertEquals(PurgeCutoff(next, later), current())
        assertNull(currentPurgeCutoff(db, study, "different", key))
        assertNull(currentPurgeCutoff(db, UUID.randomUUID(), "fixture", key))
        assertNull(currentPurgeCutoff(db, study, "fixture", UUID.randomUUID()))
        sql.execute("UPDATE api_keys SET is_revoked=true")
        assertNull(current())
    }

    private fun checkProofProjection(db: Connection, checkpoints: RestoreCheckpointRepository) {
        for (field in listOf("receipt_signature", "signing_generation")) {
            db.withTransaction(rollbackOnSuccess = true) {
                db.createStatement().use {
                    it.execute("ALTER TABLE public.participant_collection_acknowledgment RENAME COLUMN $field TO absent")
                }
                val failure = assertThrows(IllegalStateException::class.java) { checkpoints.readValidated(db) }
                assertEquals("Restore cannot preserve signed acknowledgment evidence", failure.message)
            }
        }
    }

    private fun insertSignedDecision(db: Connection, keyId: UUID): () -> Unit {
        val (study, apiKey, device) = db.createStatement().use { sql ->
            sql.executeQuery("SELECT study_id, key_id, random_device_id FROM api_keys").use {
                check(it.next())
                Triple(it.getObject(1, UUID::class.java), it.getObject(2, UUID::class.java), it.getString(3))
            }
        }
        val entry = CollectionAcknowledgmentEntry(
            studyId = study, participantId = "fixture", sourceRandomDeviceId = device, platform = CollectionPlatform.android,
            build = "research", acknowledgedSources = setOf(BATTERY), trigger = ConsentTrigger.SETTINGS_CHANGE,
            acknowledgedAt = OffsetDateTime.parse("2026-01-03T14:00:00.123456789+05:45"),
            recordedAt = OffsetDateTime.parse("2026-01-03T08:16:00.123456Z"),
            settingsVersion = 1, disclosureVersion = "fixture", manifestDigest = "ab".repeat(32), decisionSeq = 2,
        )
        val keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val invitation = UUID.randomUUID()
        val digest = "cd".repeat(32)
        val receipt = CollectionAcknowledgmentReceipt.sign(entry, invitation, apiKey, digest, keyId, 2, keys.private)
        assertTrue(receipt.verify(entry, invitation, apiKey, digest, keys.public))
        db.prepareStatement("""
            INSERT INTO public.participant_collection_acknowledgment
                (id, study_id, participant_id, source_random_device_id, platform, build, acknowledged_modules,
                 collection_trigger, acknowledged_at, acknowledged_ns, acknowledged_offset_seconds, received_at,
                 settings_version, disclosure_version, manifest_digest, decision_seq, evidence_access_code_id,
                 evidence_api_key_id, receipt_provenance, signing_key_id, signing_generation, receipt_signature)
            VALUES (?, ?, 'fixture', ?, 'android', 'research', jsonb_build_array(?::text),
                    'SETTINGS_CHANGE', ?, ?, ?, ?, 1, 'fixture', ?, 2, ?, ?, 2, ?, ?, ?)
        """.trimIndent()).use { sql ->
            sql.setObject(1, entry.id)
            sql.setObject(2, study)
            sql.setString(3, device)
            sql.setString(4, BATTERY.id)
            sql.setObject(5, entry.acknowledgedAt.truncatedTo(ChronoUnit.MICROS))
            sql.setInt(6, entry.acknowledgedAt.nano % 1_000)
            sql.setInt(7, entry.acknowledgedAt.offset.totalSeconds)
            sql.setObject(8, entry.recordedAt)
            sql.setString(9, entry.manifestDigest)
            sql.setObject(10, invitation)
            sql.setObject(11, apiKey)
            sql.setObject(12, receipt.signingKeyId)
            sql.setLong(13, receipt.generation)
            sql.setBytes(14, Base64.getUrlDecoder().decode(receipt.signature))
            assertEquals(1, sql.executeUpdate())
        }
        val original = signedRowDigest(db)
        val publicKey = keys.public
        return {
            assertEquals(original, signedRowDigest(db))
            db.prepareStatement("""
                SELECT signing_key_id, signing_generation, receipt_signature
                FROM public.participant_collection_acknowledgment WHERE id = ?
            """.trimIndent()).use { sql ->
                sql.setObject(1, entry.id)
                sql.executeQuery().use { row ->
                    assertTrue(row.next())
                    val restored = CollectionAcknowledgmentReceipt(
                        row.getObject(1, UUID::class.java), row.getLong(2), digest,
                        Base64.getUrlEncoder().withoutPadding().encodeToString(row.getBytes(3)),
                    )
                    assertTrue(restored.verify(entry, invitation, apiKey, digest, publicKey))
                }
            }
        }
    }

    // Replay must preserve the signed row and its original outbox ordinal, payload and durability.
    private fun signedRowDigest(db: Connection): String = db.createStatement().use { sql ->
        sql.executeQuery("""
            SELECT encode(sha256(record_send(a) || record_send(e)), 'hex')
            FROM public.participant_collection_acknowledgment a
            JOIN public.consent_recovery_outbox e ON e.event_id = a.id AND e.kind = 'DECISION'
            WHERE a.decision_seq = 2
        """.trimIndent()).use { rows ->
            check(rows.next())
            rows.getString(1).also { check(!rows.next()) }
        }
    }
}
