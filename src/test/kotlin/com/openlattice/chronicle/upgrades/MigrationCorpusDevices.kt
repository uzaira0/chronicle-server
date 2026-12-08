package com.openlattice.chronicle.upgrades


import com.zaxxer.hikari.HikariDataSource
import com.openlattice.chronicle.auditing.AuditingManager
import com.openlattice.chronicle.authorization.AuthorizationManager
import com.openlattice.chronicle.data.ParticipationStatus
import com.openlattice.chronicle.ids.HazelcastIdGenerationService
import com.openlattice.chronicle.services.apikeys.ApiKeyService
import com.openlattice.chronicle.services.delete.DataDeletionMode
import com.openlattice.chronicle.services.delete.DataDeletionOrchestrator
import com.openlattice.chronicle.storage.StorageResolver
import com.openlattice.chronicle.storage.rls.RLSConnectionSql
import com.openlattice.chronicle.storage.rls.RLSRequestContext
import java.security.MessageDigest
import java.sql.Connection
import java.time.OffsetDateTime
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.mockito.Mockito

internal fun lockDiagnosticDeletion(deletion: Connection, studyId: UUID) {
    deletion.prepareStatement(
        "SELECT pg_advisory_xact_lock(hashtextextended('chronicle-deletion:' || ?::text, 0))",
    ).use { statement ->
        statement.setObject(1, studyId)
        statement.executeQuery().close()
    }
}

internal fun deleteDiagnosticAndRecordCutoff(
    deletion: Connection,
    studyId: UUID,
    participantId: String,
    purgeStarted: OffsetDateTime,
) {
    deletion.prepareStatement(
        "DELETE FROM upload_diagnostics WHERE study_id = ? AND participant_id = ?",
    ).use { statement ->
        statement.setObject(1, studyId)
        statement.setString(2, participantId)
        assertEquals(1, statement.executeUpdate())
    }
    deletion.prepareStatement(
        """INSERT INTO data_deletion_operations (
            operation_id, study_id, participant_id, participant_block_token, mode, status,
            requested_by, idempotency_key, registry_version, started_at, completed_at
        ) VALUES (?, ?, NULL, chronicle_participant_block_token(?::uuid, ?), 'COLLECTED_DATA_PURGE', 'COMPLETED',
                  'migration-test', ?, 1, ?, ?)""".trimIndent(),
    ).use { statement ->
        statement.setObject(1, UUID.randomUUID())
        statement.setObject(2, studyId)
        statement.setString(3, studyId.toString())
        statement.setString(4, participantId)
        statement.setObject(5, UUID.randomUUID())
        statement.setObject(6, purgeStarted)
        statement.setObject(7, purgeStarted.plusMinutes(5))
        assertEquals(1, statement.executeUpdate())
    }
}

internal fun deleteParticipantForDevices(fixture: ConcurrentWithdrawalFixture): Pair<DataDeletionOrchestrator, UUID> {
    getConnection().use { connection ->
        executeSingleUpdate(connection,
            "UPDATE study_participants SET participation_status = 'NOT_ENROLLED' WHERE study_id = ? AND participant_id = ?",
        ) {
            it.setObject(1, fixture.studyId)
            it.setString(2, fixture.participantId)
        }
    }
    val orchestrator = DataDeletionOrchestrator(storageResolver, Mockito.mock(AuditingManager::class.java))
    return orchestrator to orchestrator.quarantineParticipant(
        fixture.studyId, fixture.participantId, DataDeletionMode.WITHDRAW_AND_ERASE,
        "migration-test", UUID.randomUUID(),
    )
}

internal fun tombstoneExpiry(rawKey: String): OffsetDateTime? =
    readTombstone(rawKey) { it.getObject("expires_at", OffsetDateTime::class.java) }

internal fun <T> readTombstone(rawKey: String, read: (java.sql.ResultSet) -> T): T? =
    getConnection().use { connection -> readTombstone(connection, sha256Hex(rawKey), read) }

internal fun <T> readTombstone(
    connection: Connection,
    keyHash: String,
    read: (java.sql.ResultSet) -> T,
): T? = connection.prepareStatement(
    "SELECT expires_at, kind FROM erased_device_key_tombstones WHERE key_hash = ?",
).use { statement ->
    statement.setString(1, keyHash)
    statement.executeQuery().use { rows -> if (rows.next()) read(rows) else null }
}

internal fun bindEnrollmentAttempt(fixture: ConcurrentWithdrawalFixture, randomDeviceId: UUID, attemptId: UUID, keyHash: String) =
    getConnection().use { connection ->
        executeSingleUpdate(
            connection,
            """
            INSERT INTO participant_form_access_codes (
                access_code_id, token_hash, study_id, participant_id, form_kind, issuer_type, issued_by,
                expires_at, exchanged_at, enrollment_attempt_id, enrollment_source_device_hash,
                enrollment_random_device_id, enrollment_manifest_digest, enrollment_request_hash,
                enrollment_proposed_key_hash, enrollment_replay_expires_at, enrollment_settings_version,
                enrollment_disclosure_version, enrollment_enabled_modules, enrollment_required_modules
            ) VALUES (?, decode(md5(?::text), 'hex'), ?, ?, 'ENROLLMENT', 'RESEARCHER', 'migration-test',
                      now() + interval '1 day', now(), ?, repeat('1', 64), ?, repeat('2', 64), repeat('3', 64),
                      ?, now() + interval '1 hour', 1, 'disclosure-v1', '[]'::jsonb, '[]'::jsonb)
            """.trimIndent(),
        ) {
            it.setObject(1, attemptId)
            it.setObject(2, attemptId)
            it.setObject(3, fixture.studyId)
            it.setString(4, fixture.participantId)
            it.setObject(5, attemptId)
            it.setObject(6, randomDeviceId)
            it.setString(7, keyHash)
        }
    }

internal fun apiKeys(resolver: StorageResolver = storageResolver) =
    ApiKeyService(resolver, Mockito.mock(HazelcastIdGenerationService::class.java), Mockito.mock(AuditingManager::class.java))

internal fun deviceKeyRows(fixture: ConcurrentWithdrawalFixture): Int = getConnection().use { connection ->
    connection.prepareStatement("SELECT count(*) FROM api_keys WHERE study_id = ?").use { statement ->
        statement.setObject(1, fixture.studyId)
        statement.executeQuery().use { resultSet ->
            assertTrue(resultSet.next())
            resultSet.getInt(1)
        }
    }
}

internal fun tombstoneKind(rawKey: String): String? =
    readTombstone(rawKey) { it.getString("kind") }

internal fun assertTombstonesCarryNoIdentifiers() = getConnection().use { connection ->
    connection.prepareStatement(
        "SELECT column_name FROM information_schema.columns WHERE table_name = 'erased_device_key_tombstones' ORDER BY column_name",
    ).use { statement ->
        statement.executeQuery().use { resultSet ->
            val columns = buildList { while (resultSet.next()) add(resultSet.getString(1)) }
            assertEquals(listOf("expires_at", "key_hash", "kind"), columns)
        }
    }
}

internal fun deleteTombstones(fixture: ConcurrentWithdrawalFixture) = getConnection().use { connection ->
    connection.prepareStatement("DELETE FROM erased_device_key_tombstones WHERE key_hash = ?").use { statement ->
        fixture.devices.forEach { device ->
            statement.setString(1, sha256Hex("ck_status__${device.keyId.toString().replace("-", "")}"))
            statement.executeUpdate()
        }
    }
}

internal fun sha256Hex(rawKey: String): String = java.security.MessageDigest.getInstance("SHA-256")
    .digest(rawKey.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

internal fun assertDeletedForDevice(fixture: ConcurrentWithdrawalFixture, keyId: UUID) {
    asDeviceApplication(fixture, keyId) { resolver ->
        val enrollment = com.openlattice.chronicle.services.enrollment.EnrollmentService(
            resolver,
            Mockito.mock(HazelcastIdGenerationService::class.java),
            Mockito.mock(com.openlattice.chronicle.services.candidates.CandidateManager::class.java),
        )
        assertEquals(
            com.openlattice.chronicle.data.ParticipationStatus.ERASED,
            enrollment.getDeviceParticipationStatus(fixture.studyId, fixture.participantId),
        )
        assertFalse(enrollment.isKnownParticipant(fixture.studyId, fixture.participantId))
    }
}

internal fun installRawDeviceKey(keyId: UUID): String {
    val rawKey = "ck_status__${keyId.toString().replace("-", "")}"
    val hash = sha256Hex(rawKey)
    getConnection().use { connection ->
        executeSingleUpdate(connection, "UPDATE api_keys SET key_hash = ? WHERE key_id = ?") {
            it.setString(1, hash)
            it.setObject(2, keyId)
        }
    }
    return rawKey
}

internal fun resetDeviceKeyExpiry(keyId: UUID) = getConnection().use { connection ->
    executeSingleUpdate(connection, "UPDATE api_keys SET expires_at = now() + interval '1 day' WHERE key_id = ?") {
        it.setObject(1, keyId)
    }
}

internal fun <T> withDeviceRequestContext(
    fixture: ConcurrentWithdrawalFixture,
    device: ConcurrentWithdrawalDevice,
    action: () -> T,
): T {
    val previous = org.springframework.security.core.context.SecurityContextHolder.getContext()
    val authentication = com.openlattice.chronicle.filters.ApiKeyAuthenticationToken(
        principal = "apikey:${device.keyId}", keyId = device.keyId, studyId = fixture.studyId,
        participantId = fixture.participantId, randomDeviceId = device.randomDeviceId,
        scope = com.openlattice.chronicle.apikey.ApiKeyScope.WRITE,
        authorities = listOf(org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_API_KEY")),
    )
    val security = org.springframework.security.core.context.SecurityContextHolder.createEmptyContext()
    security.authentication = authentication
    org.springframework.security.core.context.SecurityContextHolder.setContext(security)
    return try {
        val context = com.openlattice.chronicle.storage.rls.RLSContextManager(Mockito.mock(AuthorizationManager::class.java))
            .getCurrentUserContext()
        assertEquals(setOf(fixture.studyId), context.authorizedStudyIds)
        assertFalse(context.isAdmin)
        assertFalse(context.isDeletionWorker)
        RLSRequestContext.withContext(context, action)
    } finally { org.springframework.security.core.context.SecurityContextHolder.setContext(previous) }
}

internal fun <T> asDeviceApplication(
    fixture: ConcurrentWithdrawalFixture,
    keyId: UUID,
    block: (StorageResolver) -> T,
): T = getConnection().use { connection ->
    connection.createStatement().use { it.execute("SET ROLE chronicle_app") }
    try {
        val nonclosing = java.lang.reflect.Proxy.newProxyInstance(Connection::class.java.classLoader,
            arrayOf(Connection::class.java)) { _, method, args ->
            if (method.name == "close") null else try {
                method.invoke(connection, *(args ?: emptyArray()))
            } catch (error: java.lang.reflect.InvocationTargetException) { throw error.targetException }
        } as Connection
        val borrowed = Mockito.mock(com.zaxxer.hikari.HikariDataSource::class.java)
        Mockito.`when`(borrowed.connection).thenAnswer {
            RLSConnectionSql.applyContext(connection, requireNotNull(RLSRequestContext.current()))
            nonclosing
        }
        val resolver = Mockito.mock(StorageResolver::class.java)
        Mockito.`when`(resolver.getPlatformStorage()).thenReturn(borrowed)
        val device = fixture.devices.single { it.keyId == keyId }
        withDeviceRequestContext(fixture, device) { block(resolver) }
    } finally {
        connection.createStatement().use { statement ->
            statement.execute("RESET ROLE")
            statement.execute(com.openlattice.chronicle.storage.rls.RLSConnectionCustomizer.CONNECTION_INIT_SQL)
        }
    }
}

internal fun sweepCount(fixture: ConcurrentWithdrawalFixture, table: String): Long =
    getConnection().use { connection ->
        connection.prepareStatement("SELECT count(*) FROM $table WHERE study_id::text = ? AND participant_id = ?").use {
            it.setString(1, fixture.studyId.toString()); it.setString(2, fixture.participantId)
            it.executeQuery().use { result -> check(result.next()); result.getLong(1) }
        }
    }

internal fun studyRowCount(studyId: UUID, table: String): Long =
    getConnection().use { connection ->
        connection.prepareStatement("SELECT count(*) FROM $table WHERE study_id::text = ?").use {
            it.setString(1, studyId.toString())
            it.executeQuery().use { result -> check(result.next()); result.getLong(1) }
        }
    }

internal fun sweepCleanupRows(fixture: ConcurrentWithdrawalFixture, tables: List<String>) {
    getConnection().use { connection ->
        tables.forEach { table ->
            connection.prepareStatement("DELETE FROM $table WHERE study_id::text = ?").use {
                it.setString(1, fixture.studyId.toString()); it.executeUpdate()
            }
        }
    }
}
