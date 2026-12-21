package com.openlattice.chronicle.services.upload

import com.geekbeast.postgres.PostgresColumnDefinition
import com.geekbeast.postgres.PostgresDatatype
import com.openlattice.chronicle.mapstores.stats.ParticipantStatsMapstore
import com.openlattice.chronicle.observability.ChronicleMetrics
import com.openlattice.chronicle.storage.ChroniclePostgresTables.Companion.IOS_SCREEN_TIME_USAGE
import com.openlattice.chronicle.storage.PostgresColumns.Companion.PARTICIPANT_ID
import com.openlattice.chronicle.storage.PostgresColumns.Companion.RANDOM_DEVICE_ID
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SCREEN_TIME_APP_NAME
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SCREEN_TIME_BUNDLE_IDENTIFIER
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SCREEN_TIME_CAPTURED_AT
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SCREEN_TIME_CATEGORY_NAME
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SCREEN_TIME_DURATION_SECONDS
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SCREEN_TIME_NOTIFICATION_COUNT
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SCREEN_TIME_OBSERVATION_END
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SCREEN_TIME_OBSERVATION_START
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SCREEN_TIME_PICKUP_COUNT
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SCREEN_TIME_FIRST_PICKUP_AT
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SCREEN_TIME_LONGEST_ACTIVITY_START
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SCREEN_TIME_LONGEST_ACTIVITY_END
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SCREEN_TIME_PICKUPS_WITHOUT_APP_COUNT
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SCREEN_TIME_UPDATED_AT
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SCREEN_TIME_DEVICE_MODEL
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SCREEN_TIME_RECORD_ID
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SCREEN_TIME_ROW_KIND
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SCREEN_TIME_TIMEZONE
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SCREEN_TIME_WEB_DOMAIN
import com.openlattice.chronicle.storage.PostgresColumns.Companion.STUDY_ID
import com.openlattice.chronicle.storage.PostgresColumns.Companion.UPLOADED_AT
import com.openlattice.chronicle.storage.PurgeCutoffBatches
import com.openlattice.chronicle.storage.ScreenTimeUsageCaptures
import com.openlattice.chronicle.storage.StorageResolver
import java.sql.Connection
import java.util.UUID

/**
 * Writes iOS Screen Time (DeviceActivity App & Web Usage) uploads to [IOS_SCREEN_TIME_USAGE] in the upload
 * transaction. Each app, web-domain, device-hour or category-hour record becomes one row. Legacy captures retry by
 * content. Sequenced captures retry by scoped record ID. A retry adds no row and only fills record schema 2 values the
 * stored copy lacks, which completes a row a schema-1 server stored in reduced form. Contradictory row labels,
 * device-hour values on another row kind, a record schema 2 shape in an earlier envelope, malformed zone identifiers
 * and invalid sequence metadata refuse the batch.
 */
public class ScreenTimeUsageUploadService(private val storageResolver: StorageResolver) {

    /** One record of one upload, as the row it becomes. */
    internal class Row(
        val studyId: UUID,
        val participantId: String,
        val randomDeviceId: UUID,
        val record: ScreenTimeUsageRecord,
    )

    internal companion object {
        /** Every written column with its value; the column list and the binds both come from it. */
        val BINDINGS: List<Pair<PostgresColumnDefinition, (Row) -> Any?>> = listOf(
            STUDY_ID to { it.studyId },
            PARTICIPANT_ID to { it.participantId },
            RANDOM_DEVICE_ID to { it.randomDeviceId },
            SCREEN_TIME_RECORD_ID to { it.record.id },
            SCREEN_TIME_ROW_KIND to { it.record.rowKind.wire },
            SCREEN_TIME_CAPTURED_AT to { it.record.capturedAt },
            SCREEN_TIME_OBSERVATION_START to { it.record.observationStart },
            SCREEN_TIME_OBSERVATION_END to { it.record.observationEnd },
            SCREEN_TIME_TIMEZONE to { it.record.timezoneIdentifier },
            SCREEN_TIME_APP_NAME to { it.record.appName },
            SCREEN_TIME_BUNDLE_IDENTIFIER to { it.record.bundleIdentifier },
            SCREEN_TIME_WEB_DOMAIN to { it.record.webDomain },
            SCREEN_TIME_CATEGORY_NAME to { it.record.categoryName },
            SCREEN_TIME_DURATION_SECONDS to { it.record.durationSeconds },
            SCREEN_TIME_NOTIFICATION_COUNT to { it.record.notificationCount },
            SCREEN_TIME_PICKUP_COUNT to { it.record.pickupCount },
            PostgresColumnDefinition(ScreenTimeUsageCaptures.CAPTURE_SEQUENCE_GENERATION_COLUMN, PostgresDatatype.UUID) to
                { it.record.captureSequenceGeneration },
            PostgresColumnDefinition(ScreenTimeUsageCaptures.CAPTURE_SEQUENCE_COLUMN, PostgresDatatype.BIGINT) to
                { it.record.captureSequence },
            SCREEN_TIME_FIRST_PICKUP_AT to { it.record.firstPickupAt },
            SCREEN_TIME_LONGEST_ACTIVITY_START to { it.record.longestActivityStart },
            SCREEN_TIME_LONGEST_ACTIVITY_END to { it.record.longestActivityEnd },
            SCREEN_TIME_PICKUPS_WITHOUT_APP_COUNT to { it.record.pickupsWithoutAppCount },
            SCREEN_TIME_UPDATED_AT to { it.record.screenTimeUpdatedAt },
            SCREEN_TIME_DEVICE_MODEL to { it.record.deviceModel },
        )

        /**
         * Stores one record. A record that is already stored as the same capture ([ScreenTimeUsageCaptures.sameCaptureSql])
         * adds no row; its record schema 2 values fill the stored row's empty ones, so an original the iPhone app re-sends
         * after a schema-1 server took its reduced copy completes that copy. A stored value is never replaced, and an
         * already complete row is not rewritten. Identity, times, zone and counts stay as first stored. uploaded_at is
         * the SQL receipt instant of the first copy.
         */
        private val STORE_SQL: String = run {
            val table = IOS_SCREEN_TIME_USAGE.name
            val columns = BINDINGS.joinToString(", ") { it.first.name }
            val incoming = BINDINGS.joinToString(", ") { (column, _) -> "?::${column.datatype.sql()} AS ${column.name}" }
            val sameCapture = ScreenTimeUsageCaptures.sameCaptureSql("stored", "incoming")
            val values = ScreenTimeUsageCaptures.SCHEMA_TWO_VALUES.map { it.name }
            """
            WITH incoming AS (SELECT $incoming),
            completed AS (
                UPDATE $table AS stored
                SET ${values.joinToString(", ") { "$it = COALESCE(stored.$it, incoming.$it)" }}
                FROM incoming
                WHERE $sameCapture
                  AND (${values.joinToString(" OR ") { "(stored.$it IS NULL AND incoming.$it IS NOT NULL)" }})
            )
            INSERT INTO $table ($columns, ${UPLOADED_AT.name})
            SELECT $columns, now() FROM incoming
            WHERE NOT EXISTS (SELECT 1 FROM $table AS stored WHERE $sameCapture)
            ON CONFLICT DO NOTHING
            """.trimIndent()
        }
    }

    /**
     * Stores the whole [envelope] when the collection gate and erasure cutoff admit each observation.
     *
     * @return the number of records submitted, whether this upload stored them, completed them or found them stored.
     */
    public fun upload(studyId: UUID, participantId: String, randomDeviceId: UUID, envelope: ScreenTimeUsageEnvelope): Int {
        validate(envelope)
        // The V17 table has no selection columns; only the PG19 layout stores selection rows.
        envelope.records.forEach {
            requireUploadRow(it.rowKind != ScreenTimeUsageRowKind.SELECTION) {
                "Screen Time record ${it.id} is a selection row, which this storage layout does not keep"
            }
        }
        PurgeCutoffBatches.withFullyPermittedBatch(
            storageResolver.getPlatformStorage(), studyId, participantId, envelope.records,
            { ScreenTimeUsageCaptures.firstCoveredInstant(it.capturedAt, it.observationStart) }, "ios_screen_time",
        ) { connection, retained ->
            val knownDays = retained.mapNotNullTo(mutableSetOf()) { record ->
                record.knownZone()?.let { record.capturedAt.atZoneSameInstant(it).toLocalDate() }
            }
            store(connection, retained.map { Row(studyId, participantId, randomDeviceId, it) })
            if (retained.isNotEmpty()) {
                ParticipantStatsMapstore(storageResolver.getPlatformStorage())
                    .recordIosUploadUsing(connection, studyId, participantId, retained.map { it.capturedAt }, knownDays)
            }
        }
        ChronicleMetrics.uploadTotal.labels("ios_screen_time").inc()
        return envelope.records.size
    }

    private fun validate(envelope: ScreenTimeUsageEnvelope) {
        requireUploadBatchSize(envelope.records.size)
        envelope.records.forEach {
            it.requireLabelsMatchRowKind()
            it.requireDeviceHourValues()
            it.requireSelectionValues()
            it.requireFitsSchema(envelope.schemaVersion)
            it.requireValidCaptureSequence()
        }
    }

    internal fun uploadModern(ingest: StorageIngest, envelope: ScreenTimeUsageEnvelope): Int {
        validate(envelope)
        val count = ingest.screenTime(envelope)
        if (count > 0) {
            val days = envelope.records.mapNotNullTo(mutableSetOf()) { record ->
                record.knownZone()?.let { record.capturedAt.atZoneSameInstant(it).toLocalDate() }
            }
            ParticipantStatsMapstore(storageResolver.getPlatformStorage()).recordIosUploadUsing(
                ingest.db, ingest.request.studyId, ingest.request.participantId, envelope.records.map { it.capturedAt }, days,
            )
        }
        ChronicleMetrics.uploadTotal.labels("ios_screen_time").inc()
        return count
    }

    private fun store(connection: Connection, rows: List<Row>) {
        if (rows.isEmpty()) return
        connection.prepareStatement(STORE_SQL).use { statement ->
            rows.forEach { row ->
                BINDINGS.forEachIndexed { index, (_, value) -> statement.setObject(index + 1, value(row)) }
                statement.addBatch()
            }
            statement.executeBatch()
        }
    }

}
