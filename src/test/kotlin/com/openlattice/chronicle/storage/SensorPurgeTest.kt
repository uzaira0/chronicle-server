package com.openlattice.chronicle.storage

import com.openlattice.chronicle.testing.executeFixture
import com.openlattice.chronicle.testing.queryFixture
import com.openlattice.chronicle.testing.updateFixture
import com.google.protobuf.ByteString
import com.openlattice.chronicle.android.AndroidSensorSample
import com.openlattice.chronicle.android.AndroidSensorType
import com.openlattice.chronicle.android.RejectedUploadRow
import com.openlattice.chronicle.android.UploadRowRejectionReason.CUTOFF_UNRESOLVED
import com.openlattice.chronicle.collection.IosBatteryEvent
import com.openlattice.chronicle.ios.IosBatteryUpload
import com.openlattice.chronicle.sensor.SensorSource
import com.openlattice.chronicle.services.studies.CollectionUploadAuthorization
import com.openlattice.chronicle.services.studies.CollectionUploadRequest
import com.openlattice.chronicle.services.upload.DiscardedBurst
import com.openlattice.chronicle.services.upload.StorageIngest
import com.openlattice.chronicle.services.upload.UploadRowRejectedException
import com.openlattice.chronicle.services.upload.IngestRow
import com.openlattice.chronicle.services.upload.batteryWireBytes
import com.openlattice.chronicle.services.upload.iosBatteryEvent
import com.openlattice.chronicle.services.upload.parseIosBattery
import com.openlattice.chronicle.services.upload.storeBattery
import com.openlattice.chronicle.services.upload.sensorSamples
import com.openlattice.chronicle.services.upload.writeSensorBursts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.Test
import java.nio.ByteBuffer
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

class SensorPurgeTest {
    private val study = UUID.randomUUID()
    private val device = UUID.randomUUID()
    private val operation = UUID.randomUUID()
    private val lease = UUID.randomUUID()
    private val second = Instant.now().epochSecond - 10
    private val cutoff = Instant.ofEpochSecond(second, 2_000)

    private val jsonSamples = listOf(0L, 3000L, 1000L, 2000L).map { nanos ->
        AndroidSensorSample(UUID.randomUUID(), AndroidSensorType.accelerometer,
            Instant.ofEpochSecond(second, nanos).atOffset(ZoneOffset.UTC), "UTC", values = listOf(nanos.toFloat()))
    }

    private val upload = CollectionUploadRequest(study, "fixture", device, 1, 1)
    private fun ingest(db: Connection) = StorageIngest(db, upload, 250, 100)

    // Capture order goes backwards. A repeated purge must retain original positions 1 and 3.
    private fun capture(seq: Long, origin: Long = second) = SensorCapture(sensorBurst()
        .setCaptureSeq(seq).apply { burstStartBuilder.setSeconds(origin).setNanos(0) }
        .clearDeltaNs().addAllDeltaNs(listOf(0L, 3000L, 1000L, 2000L))
        .clearAccuracy().addAllAccuracy(listOf(1, -128, 3, 127))
        .setValueCount(2).clearValues()
        .addAllValues(listOf(1, Int.MIN_VALUE, 3, 0, 5, 0x7f800001, 7, 0x7fc00042))
        .build())

    private fun gyroscope(origin: Long) = SensorCapture(capture(3, origin).burst.toBuilder()
        .setSource(SensorSource.ANDROID_SENSOR_GYROSCOPE).build())

    @Test fun durablePurgeRetainsExactRetryProjectionAcrossBothCodecs() {
        val port = System.getenv("STORAGE_FRESH_PORT")
        assumeNotNull(port)
        val url = "jdbc:postgresql://127.0.0.1:${port.toInt()}/chronicle_fresh?socketTimeout=15"
        DriverManager.getConnection(url, "fresh_owner", System.getenv("POSTGRES_PASSWORD")).use { db ->
            db.autoCommit = false
            seed(db)
            fun erase() {
                db.createStatement().use { it.execute("SET LOCAL ROLE chronicle_app") }
                ConsentRecovery.eraseStorage(db, operation, lease)
                db.createStatement().use { it.execute("RESET ROLE") }
            }
            val pending = db.setSavepoint()
            assertEquals("CB017", assertThrows(SQLException::class.java) { erase() }.sqlState)
            db.rollback(pending)
            db.createStatement().use { sql ->
                assertEquals(1, sql.updateFixture(
                    "UPDATE consent_recovery_outbox SET durable_at=clock_timestamp() WHERE event_id=?", operation,
                ))
                val durable = db.setSavepoint()
                erase()
                checkProjection(db)
                db.rollback(durable)
                sql.queryFixture("SELECT count(*) FROM sensor_erasure_tombstones JOIN devices USING (device_id) " +
                    "WHERE study_id=?", study) { rows ->
                    check(rows.next())
                    assertEquals(0, rows.getInt(1))
                }
                sql.queryFixture("SELECT sum(reading_count) FROM android_sensor_bursts WHERE study_key IN " +
                    "(SELECT study_key FROM studies WHERE study_id=?)", study) { rows ->
                    check(rows.next())
                    assertEquals(23, rows.getInt(1))
                }
                erase()
                val first = checkProjection(db)
                erase()
                assertEquals(first, checkProjection(db))
                sql.queryFixture("""
                    SELECT attempt_count, deleted_rows FROM data_deletion_steps WHERE operation_id=?
                      AND asset_id IN ('storage:android_sensor_bursts','storage:trimmed_sensor_readings')
                      AND status='VERIFIED' AND residual_rows=0 ORDER BY asset_id
                """, operation) { rows ->
                    check(rows.next())
                    assertEquals(2, rows.getInt(1))
                    assertEquals(2, rows.getInt(2))
                    check(rows.next())
                    assertEquals(2, rows.getInt(1))
                    assertEquals(5, rows.getInt(2))
                }
            }
            verifyReplays(db)
            verifyCutoffAdmission(db)
            db.rollback()
        }
    }

    @Test fun batteryPurgeRejectsClockEditsAndRequiresCurrentEvidenceForNewRows() {
        val port = System.getenv("STORAGE_FRESH_PORT")
        assumeNotNull(port)
        val url = "jdbc:postgresql://127.0.0.1:${port.toInt()}/chronicle_fresh?socketTimeout=15"
        DriverManager.getConnection(url, "fresh_owner", System.getenv("POSTGRES_PASSWORD")).use { db ->
            db.autoCommit = false
            seedParticipant(db, "Ios", "ios_battery")
            val original = parseIosBattery(batteryWireBytes()).events.single()
            val native = IngestRow("native", original.recordedAt).recordId()
            val old = listOf(original, original.copy(recordId = native))
            assertEquals(2, ingest(db).iosBatteryEvent(old))
            seedPurge(db)
            db.createStatement().use { sql ->
                sql.executeFixture("""
                    UPDATE consent_recovery_outbox SET durable_at=clock_timestamp() WHERE event_id=?;
                    SET LOCAL ROLE chronicle_app;
                """, operation)
                repeat(2) { ConsentRecovery.eraseStorage(db, operation, lease) }
                sql.executeFixture("""
                    RESET ROLE;
                    UPDATE data_deletion_operations SET status='COMPLETED', participant_id=NULL, completed_at=now(),
                        worker_lease_token=NULL, worker_lease_expires_at=NULL WHERE operation_id=?;
                """, operation)
                val key = UUID.randomUUID()
                bindDecision(db, key, "ios", "ios_battery")
                val request = CollectionUploadRequest(study, "fixture", device, 1, 1, key)
                checkErasedBatteryReplays(db, request, old, setOf(original.recordId, native))
                sql.queryFixture("SELECT count(*) FROM streams WHERE study_id=?", study) { rows ->
                    check(rows.next())
                    assertEquals(0, rows.getInt(1))
                }
                checkNewBatteryHeldUntilConfirmed(db, request)
            }
            db.rollback()
        }
    }

    private fun purgeWriter(db: Connection, request: CollectionUploadRequest) = StorageIngest(db, request, 250, 100)

    private fun UUID.bytes() = ByteString.copyFrom(ByteBuffer.allocate(16)
        .putLong(mostSignificantBits).putLong(leastSignificantBits).array())

    private fun batteryBatch(id: UUID, proof: UUID? = null, at: Instant = cutoff) = parseIosBattery(
        IosBatteryUpload.parseFrom(batteryWireBytes()).toBuilder().apply {
            getRecordsBuilder(0).setRecordId(id.bytes()).setRecordedAtSeconds(at.epochSecond)
                .setRecordedAtNanos(at.nano).apply { if (proof != null) setErasureOperationId(proof.bytes()) }
        }.build().toByteArray()
    )

    private fun checkErasedBatteryReplays(
        db: Connection, request: CollectionUploadRequest, old: List<IosBatteryEvent>, erasedIds: Set<UUID>,
    ) {
        val shifted = old.map { it.copy(recordedAt = cutoff.plusSeconds(1).atOffset(ZoneOffset.UTC)) }
        for (events in listOf(old, shifted)) {
            val json = purgeWriter(db, request)
            assertEquals(0, json.iosBatteryEvent(events))
            assertEquals(erasedIds, json.erasedBatteryIds)
            for (event in events) {
                val proto = purgeWriter(db, request)
                assertEquals(0, proto.storeBattery(batteryBatch(event.recordId, operation, event.recordedAt.toInstant())))
                assertEquals(setOf(event.recordId), proto.erasedBatteryIds)
            }
        }
    }

    private fun checkNewBatteryHeldUntilConfirmed(db: Connection, request: CollectionUploadRequest) {
        fun writer() = purgeWriter(db, request)
        val fresh = UUID.randomUUID()
        fun held(block: () -> Unit) {
            val savepoint = db.setSavepoint()
            val error = assertThrows(UploadRowRejectedException::class.java) { block() }
            assertEquals(listOf(RejectedUploadRow(fresh.toString(), CUTOFF_UNRESOLVED)), error.rejectedRows)
            db.rollback(savepoint)
        }
        val early = batteryBatch(fresh, at = cutoff.minusNanos(1))
        held { writer().iosBatteryEvent(early.events) }
        held { writer().storeBattery(early) }
        held { writer().iosBatteryEvent(batteryBatch(fresh).events) }
        held { writer().storeBattery(batteryBatch(fresh)) }
        held { writer().storeBattery(batteryBatch(fresh, UUID.randomUUID())) }
        held { ingest(db).storeBattery(batteryBatch(fresh, operation)) }
        val confirmed = batteryBatch(fresh, operation)
        assertEquals(1, writer().storeBattery(confirmed))
        assertEquals(1, writer().storeBattery(batteryBatch(fresh)))
        val missing = batteryBatch(UUID.randomUUID())
        val error = assertThrows(UploadRowRejectedException::class.java) {
            writer().storeBattery(confirmed.copy(events = confirmed.events + missing.events))
        }
        assertEquals(listOf(RejectedUploadRow(missing.events.single().recordId.toString(), CUTOFF_UNRESOLVED)),
            error.rejectedRows)
    }

    private fun verifyReplays(db: Connection) {
        val kept = listOf(jsonSamples[1], jsonSamples[3])
        db.createStatement().use { sql ->
            sql.execute("""
                UPDATE data_deletion_operations SET status='COMPLETED', participant_id=NULL, completed_at=now(),
                    worker_lease_token=NULL, worker_lease_expires_at=NULL WHERE operation_id='$operation';
                SET LOCAL app.is_admin='false';
                SET LOCAL app.is_deletion_worker='false';
                SET LOCAL ROLE chronicle_app;
            """)
            sql.executeQuery("""
                SELECT sample_id FROM client_sensor_ids JOIN streams USING (stream_id)
                WHERE study_id='$study' ORDER BY original_position
            """).use { rows ->
                assertEquals(kept.map { it.id }, buildList { while (rows.next()) add(rows.getObject(1, UUID::class.java)) })
            }
            val retry = listOf(capture(1).project(cutoff), capture(2).project(cutoff))
            assertEquals(0, SensorBurstWriter(db).write(upload, retry, retry.size, 1, 250, 100))
            assertEquals(2, ingest(db).sensorSamples(kept.reversed(), 2))
            sql.executeQuery("""
                SELECT records_duplicate FROM uploads JOIN devices USING (device_id)
                WHERE study_id='$study' ORDER BY upload_id DESC LIMIT 1
            """).use { rows ->
                check(rows.next())
                assertEquals(2, rows.getInt(1))
            }
            assertThrows(UploadRowRejectedException::class.java) {
                ingest(db).sensorSamples(listOf(kept.last().copy(values = listOf(12f))), 1)
            }
        }
    }

    private fun verifyCutoffAdmission(db: Connection) = db.createStatement().use { sql ->
        val key = UUID.randomUUID()
        val request = CollectionUploadRequest(study, "fixture", device, 1, 1, key)
        val unbound = SensorCutoff(cutoff, null)
        assertEquals(unbound, ParticipantPurgeCutoff.sensorCutoff(db, request))
        bindDecision(db, key, "android", "android_sensor_rotation_vector")
        for (other in listOf(request.copy(apiKeyId = null), request.copy(apiKeyId = UUID.randomUUID()),
            request.copy(randomDeviceId = UUID.randomUUID()), request.copy(decisionSeq = 2), request.copy(settingsVersion = 0))) {
            assertEquals(unbound, ParticipantPurgeCutoff.sensorCutoff(db, other))
        }
        val durable = db.setSavepoint()
        sql.execute("""
            RESET ROLE;
            UPDATE consent_recovery_outbox SET durable_at=NULL WHERE event_id='$operation';
            SET LOCAL ROLE chronicle_app;
        """)
        assertEquals(unbound, ParticipantPurgeCutoff.sensorCutoff(db, request))
        db.rollback(durable)
        assertEquals(unbound, ParticipantPurgeCutoff.operationCutoff(
            db, request, com.openlattice.chronicle.collection.CollectionPlatform.ios,
        ))
        val bound = ParticipantPurgeCutoff.sensorCutoff(db, request)
        assertEquals(SensorCutoff(cutoff, operation), bound)
        verifyErasedReceipts(db, request)
        fun write(vararg rows: SensorCapture): Int = SensorBurstWriter(db).write(
            request, rows.map { it.forUpload(bound) }, rows.size, 1, 250, 100,
        )
        val retry = capture(1)
        val fresh = capture(5)
        val later = capture(6, second + 1)
        val refusal = assertThrows(UploadRowRejectedException::class.java) { write(retry, fresh, later) }
        assertEquals(listOf(fresh, later).map { RejectedUploadRow(it.id, CUTOFF_UNRESOLVED) }, refusal.rejectedRows)
        assertEquals(2, write(retry, fresh.withOperation(operation)))
        assertEquals(0, write(retry, fresh))
        assertEquals(4, write(later.withOperation(operation)))
        assertEquals(0, write(later))
    }

    private fun verifyErasedReceipts(db: Connection, request: CollectionUploadRequest) {
        // The rotation-vector stream survived the purge. The gyroscope stream did not.
        val exact = listOf(capture(3, second - 1), gyroscope(second - 1))
        val shifted = listOf(capture(3, second + 1), gyroscope(second + 1)).map { it.withOperation(operation) }
        val auth = CollectionUploadAuthorization(exact.map { it.source }.toSet(), emptySet(), 1, emptySet())
        for (input in listOf(exact, shifted)) {
            val receipt = writeSensorBursts(db, request, input, auth, 250, 100) { error("Erased readings inserted") }
            assertEquals(1L, receipt.decisionSeq)
            assertTrue(receipt.accepted.isEmpty())
            assertEquals(exact.map { DiscardedBurst(it.source.id, 3, "ERASED") }, receipt.discarded)
        }
        assertTrue(ParticipantPurgeCutoff.erasedBursts(db, request.copy(randomDeviceId = UUID.randomUUID()), exact).isEmpty())
        db.createStatement().use { sql ->
            sql.queryFixture("""
                SELECT count(*) FROM streams JOIN sources USING (source_id)
                WHERE study_id=? AND name='android_sensor_gyroscope'
            """, study) { rows ->
                check(rows.next())
                assertEquals(0, rows.getInt(1))
            }
        }
        checkProjection(db)
    }

    private fun checkProjection(db: Connection): List<String> = db.createStatement().use { sql ->
        sql.executeQuery("""
            SELECT b.*, encode(payload,'hex') AS encoded FROM android_sensor_bursts b
            JOIN studies USING (study_key) WHERE study_id='$study' AND capture_seq >= 0 ORDER BY capture_seq
        """).use { rows ->
            listOf(capture(1), capture(2), capture(4, second + 1)).map { capture ->
                check(rows.next())
                val expected = capture.project(cutoff)
                val codec = if (capture.burst.captureSeq == 2L) SensorBurstCodec.ZSTD else SensorBurstCodec.PCO
                assertEquals(capture.burst.captureSeq, rows.getLong("capture_seq"))
                assertEquals(capture.start, rows.getObject("burst_start", OffsetDateTime::class.java))
                assertEquals(capture.end, rows.getObject("burst_end", OffsetDateTime::class.java))
                assertEquals(expected.offsets.size, rows.getInt("reading_count"))
                assertEquals(expected.flags, rows.getInt("quality_flags"))
                assertEquals(codec, rows.getInt("codec"))
                assertTrue(expected.matches(rows.getBytes("payload"), codec))
                rows.getString("encoded")
            }.also { check(!rows.next()) }
        }
    }

    private fun bindDecision(db: Connection, key: UUID, platform: String, source: String) = db.createStatement().use { sql ->
        sql.executeFixture("""
            RESET ROLE;
            SET LOCAL app.is_admin='true';
            SET LOCAL app.is_deletion_worker='true';
            UPDATE participant_purge_cutoffs SET erasure_operation_id=? WHERE study_id=?;
            INSERT INTO api_keys(key_id,study_id,key_hash,key_prefix,scope,created_by,expires_at,participant_id,random_device_id)
            VALUES (?,?,?,'prefix','MOBILE','fixture',now()+interval '1 day','fixture',?);
            INSERT INTO participant_collection_acknowledgment
                (id,study_id,participant_id,source_random_device_id,platform,build,acknowledged_modules,
                 collection_trigger,acknowledged_at,acknowledged_ns,acknowledged_offset_seconds,
                 settings_version,disclosure_version,manifest_digest,decision_seq,evidence_access_code_id,
                 evidence_api_key_id,receipt_provenance,signing_key_id,signing_generation,receipt_signature)
            VALUES (gen_random_uuid(),?,'fixture',?,?,'research',jsonb_build_array(?::text),
                    'SETTINGS_CHANGE',now(),0,0,1,'fixture',repeat('a',64),1,gen_random_uuid(),
                    ?,3,gen_random_uuid(),1,decode(repeat('00',64),'hex'));
            SET LOCAL app.is_admin='false';
            SET LOCAL app.is_deletion_worker='false';
            SET LOCAL ROLE chronicle_app;
        """, operation, study, key, study, key, device, study, device, platform, source, key)
    }

    private fun seedParticipant(db: Connection, platform: String, source: String) = db.createStatement().use { sql ->
        val settings = """{"DataCollection":{"settingsVersion":1,"${platform.lowercase()}":{"sources":{"$source":{"enabled":true}}}}}"""
        sql.executeFixture("""
            INSERT INTO studies (study_id,title,settings) VALUES (?,'Sensor purge',
                ?);
            WITH candidate AS (INSERT INTO candidates(candidate_id) VALUES (gen_random_uuid()) RETURNING candidate_id)
            INSERT INTO study_participants(study_id,participant_id,candidate_id,participation_status)
            SELECT ?,'fixture',candidate_id,'ENROLLED' FROM candidate;
            INSERT INTO devices(study_id,participant_id,random_device_id,device_type,source_device)
            VALUES (?,'fixture',?,?,'{}');
            SELECT set_config('app.authorized_studies', ?, true);
            SELECT chronicle_sensor_partitions_ensure(study_key) FROM studies WHERE study_id=?;
            SET LOCAL ROLE chronicle_app;
        """, study, settings, study, study, device, platform, study, study)
    }

    private fun seed(db: Connection) {
        seedParticipant(db, "Android", "android_sensor_rotation_vector")
        val rows = listOf(capture(1).project(null), capture(2).project(cutoff.minusNanos(1000)),
            capture(3, second - 1).project(null), capture(4, second + 1).project(null), gyroscope(second - 1).project(null))
        val writer = SensorBurstWriter(db) { projection ->
            val codec = if (projection.capture.burst.captureSeq == 2L) SensorBurstCodec.ZSTD else SensorBurstCodec.PCO
            SensorBurstCodec.Encoded(codec, SensorBurstCodec.encode(projection.offsets, projection.axes,
                projection.accuracy, codec, projection.positions, 4))
        }
        assertEquals(19, writer.write(upload, rows, rows.size, 1, 250, 100))
        assertEquals(4, ingest(db).sensorSamples(jsonSamples, jsonSamples.size))
        seedPurge(db)
    }

    private fun seedPurge(db: Connection) = db.createStatement().use { sql ->
        sql.execute("""
            RESET ROLE;
            SET LOCAL app.is_admin='true';
            SET LOCAL app.is_deletion_worker='true';
            INSERT INTO participant_purge_cutoffs(study_id,participant_block_token,cutoff_at)
            VALUES ('$study',chronicle_participant_block_token('$study','fixture'),'$cutoff');
            INSERT INTO data_deletion_operations(operation_id,study_id,participant_id,mode,status,requested_by,
                idempotency_key,registry_version)
            VALUES ('$operation','$study','fixture','COLLECTED_DATA_PURGE','QUARANTINED','fixture',gen_random_uuid(),1);
            UPDATE data_deletion_operations SET status='ERASING',started_at='$cutoff',worker_lease_token='$lease',
                worker_lease_expires_at=now()+interval '30 minutes' WHERE operation_id='$operation';
        """)
    }
}
