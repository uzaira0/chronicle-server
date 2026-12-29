package com.openlattice.chronicle.services.upload

import com.geekbeast.mappers.mappers.ObjectMappers
import com.openlattice.chronicle.android.RejectedUploadRow
import com.openlattice.chronicle.android.UploadRowRejectionReason
import com.openlattice.chronicle.services.studies.CollectionUploadRequest
import com.openlattice.chronicle.storage.ParticipantPurgeCutoff
import com.openlattice.chronicle.configuration.MobileApiRequestFilter
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes
import java.sql.Connection
import java.sql.ResultSet
import java.time.OffsetDateTime
import java.time.temporal.ChronoUnit.MICROS
import java.util.UUID

/** Dedicated Android IDs are opaque strings. Exact replays acknowledge the same IDs. */
internal data class AndroidRowReceipt(val acceptedIds: List<String>, val settingsVersion: Int) {
    companion object {
        const val HEADER = com.openlattice.chronicle.generated.ChronicleHeaders.ROW_RECEIPT_HEADER
        val attribute = AndroidRowReceipt::class.java.name

        fun stage(family: Int, rows: List<IngestRow>, request: CollectionUploadRequest) {
            if (family != 4 && family !in 6..14 && family !in 28..31) return
            val http = (RequestContextHolder.getRequestAttributes() as? ServletRequestAttributes)?.request ?: return
            if (http.getHeader(HEADER) != "1") return
            val version = request.settingsVersion ?: return
            if (version <= 0 || request.decisionSeq == null) return
            http.setAttribute(attribute, AndroidRowReceipt(rows.map { it.clientId }, version))
        }
    }
}

/** One authorized request on the guard's connection. No independent commit, including on replay. */
internal class StorageIngest(
    val db: Connection,
    val request: CollectionUploadRequest,
    private val bodyBytes: Int,
    private val wireBytes: Int,
) {
    init {
        check(!db.autoCommit && db.transactionIsolation == Connection.TRANSACTION_READ_COMMITTED)
    }

    // ATTACH locks the shared foreign-key targets (builds, streams, time_zones) in a different
    // order from uploads. Join the shared gate before any of those writes, across studies.
    val device = query("""
        SELECT device_id, pg_advisory_xact_lock_shared(83412, 0) FROM devices WHERE study_id = ? AND participant_id = ? AND random_device_id = ?
    """, request.studyId, request.participantId, request.randomDeviceId) { it.getInt(1) }.single()

    val cutoff by lazy { ParticipantPurgeCutoff.load(db, request.studyId, request.participantId) }
    var erasedBatteryIds: Set<UUID> = emptySet()

    fun stream(source: String): Long {
        // Skip existing identities before nextval. ON CONFLICT still covers concurrent first registrations.
        execute("""
            INSERT INTO streams (study_id, study_key, participant_id, device_id, source_id)
            SELECT study_id, study_key, participant_id, device_id, source_id
            FROM devices JOIN studies USING (study_id) CROSS JOIN sources
            WHERE device_id = ? AND name = ? AND is_active
              AND NOT EXISTS (SELECT FROM streams WHERE device_id = devices.device_id AND source_id = sources.source_id)
            ON CONFLICT DO NOTHING
        """, device, source)
        // The next READ COMMITTED statement sees the previous writer's commit after a lock wait.
        return query("""
            SELECT stream_id, pg_advisory_xact_lock(stream_id)
            FROM streams JOIN sources USING (source_id) WHERE device_id = ? AND name = ? AND is_active
        """, device, source) { it.getLong(1) }.single()
    }

    var freshCount: Int = 0
        private set

    fun receipt(family: Int, sent: Int, admitted: Int, fresh: Int): Long = query("""
        INSERT INTO uploads (received_at, device_id, settings_revision, decision_seq, records_sent, records_stored,
            records_duplicate, records_rejected, body_bytes, wire_bytes, family, outcome)
        VALUES (now(), ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1) RETURNING upload_id
    """, device, request.settingsVersion.takeIf { request.decisionSeq != null }, request.decisionSeq,
        sent, fresh, admitted - fresh, sent - admitted, bodyBytes, wireBytes, family) { it.getLong(1) }.single().also { freshCount = fresh }

    private val codes by lazy {
        query("SELECT code_list, name, code FROM code_values") {
            (it.getString(1) to it.getString(2)) to it.getInt(3)
        }.toMap()
    }

    fun code(list: String, value: String?): Int? = value?.let {
        codes[list to it] ?: throw UploadRowRejectedException("Unknown value for $list")
    }

    private val zones = mutableMapOf<String, Int>()
    fun zone(name: String): Int = zones.getOrPut(name) {
        execute("""
            INSERT INTO time_zones(name)
            SELECT ? WHERE NOT EXISTS (SELECT FROM time_zones WHERE name = ?)
            ON CONFLICT DO NOTHING
        """, name, name)
        query("SELECT zone_id FROM time_zones WHERE name = ?", name) { it.getInt(1) }.single()
    }

    private val builds = mutableMapOf<List<String>, Int>()
    fun build(platform: String, version: String?, distribution: String = "", number: String = ""): Int {
        val parts = listOf(platform, distribution, version.orEmpty(), number)
        return builds.getOrPut(parts) {
            val keys = parts.toTypedArray()
            execute("""
                INSERT INTO builds(platform, distribution, version, build_number)
                SELECT ?, ?, ?, ? WHERE NOT EXISTS (
                    SELECT FROM builds WHERE platform = ? AND distribution = ? AND version = ? AND build_number = ?
                ) ON CONFLICT DO NOTHING
            """, args = keys + keys)
            query("SELECT build_id FROM builds WHERE platform = ? AND distribution = ? AND version = ? AND build_number = ?",
                args = keys) { it.getInt(1) }.single()
        }
    }

    /** Table and field identifiers are constants from the server's typed projectors. */
    fun write(
        family: Int, source: String, table: String, rows: List<IngestRow>, sent: Int = rows.size,
        spans: List<IngestRow> = emptyList(),
    ): Int {
        requireUploadBatchSize(sent)
        val all = if (spans.isEmpty()) rows else rows + spans
        requireUploadRow(all.distinctBy { it.clientId }.size == all.size) { "Duplicate client record ID" }
        if (all.isEmpty()) {
            receipt(family, sent, 0, 0)
            AndroidRowReceipt.stage(family, all, request)
            return 0
        }
        // A phone clock alone cannot prove erasure. prepare accepts only exact replays for these rows.
        ParticipantPurgeCutoff.requireResolvedCutoff(all, all.filter {
            it.replayOnly || ParticipantPurgeCutoff.permits(cutoff, it.first)
        }, source) { it.clientId }
        val stream = stream(source)
        // A diagnostics request can populate two tables, with one lock, receipt and byte count.
        val primary = prepare(stream, source, table, rows)
        val releases = if (spans.isEmpty()) null else prepare(stream, source, "release_spans", spans)
        val upload = receipt(family, sent, all.size, primary.fresh + (releases?.fresh ?: 0))
        primary.insert(upload)
        releases?.insert?.invoke(upload)
        AndroidRowReceipt.stage(family, all, request)
        return all.size
    }

    private class Prepared(val fresh: Int, val insert: (Long) -> Unit)

    private fun prepare(stream: Long, source: String, table: String, rows: List<IngestRow>): Prepared {
        if (rows.isEmpty()) return Prepared(0) {}
        val androidDiagnostics = source == "android_upload_diagnostics" && table == UploadDiagnosticsUploadService.TABLE
        val newAliases = mutableMapOf<String, UUID>()
        val incoming = assignIds(stream, table, rows, newAliases)
        val fields = rows.first().fields.keys
        check(rows.all { it.fields.keys == fields })
        val columns = fields.joinToString()
        val screenTime = table == "ios_screen_time_captures"
        val repeated = if (screenTime) groupLegacyScreenTime(rows) else emptySet()
        val payload = mapper.writeValueAsString(rows.map { row -> row.screenLabels?.let { row.fields + it } ?: row.fields })
        checkDiagnosticIds(stream, source, table, payload, incoming.keys)
        val existing = checkReplays(table, fields, payload, incoming, androidDiagnostics)
        if (androidDiagnostics && existing.isNotEmpty()) execute(MERGE_DIAGNOSTICS, payload)
        val duplicates = existing.keys + repeated
        val fresh = rows.size - duplicates.size
        newAliases.values.removeAll(duplicates)
        if (newAliases.isNotEmpty()) {
            check(execute("""
                INSERT INTO client_record_ids(stream_id, client_id, record_id)
                SELECT ?, * FROM unnest(?::text[], ?::uuid[])
            """, stream, newAliases.keys.toTypedArray(), newAliases.values.toTypedArray()) == newAliases.size)
        }
        return Prepared(fresh) { upload ->
            if (fresh == 0) return@Prepared
            val insertPayload = if (screenTime) {
                val pending = incoming.filterKeys { it !in duplicates }.values
                val items = screenTimeItems(stream, pending.mapTo(linkedSetOf()) { checkNotNull(it.screenLabels) },
                    mapper::writeValueAsString)
                mapper.writeValueAsString(pending.map { row ->
                    row.fields.apply { put("screen_time_item_id", items.getValue(checkNotNull(row.screenLabels))) }
                })
            } else payload
            check(execute("""
                INSERT INTO public.$table (upload_id, $columns)
                SELECT ?, $columns FROM json_populate_recordset(NULL::public.$table, ?::json)
                WHERE record_id <> ALL(?::uuid[])
            """, upload, insertPayload, duplicates.toTypedArray()) == fresh)
        }
    }

    private fun assignIds(
        stream: Long, table: String, rows: List<IngestRow>, newAliases: MutableMap<String, UUID>,
    ): Map<UUID, IngestRow> {
        val aliases = query("""
            SELECT client_id, record_id FROM client_record_ids WHERE stream_id = ? AND client_id = ANY(?)
        """, stream, rows.map { it.clientId }.toTypedArray()) {
            it.getString(1) to it.getObject(2, UUID::class.java)
        }.toMap()
        val moved = mutableMapOf<UUID, String>()
        val incoming = rows.associateBy { row ->
            val id = aliases[row.clientId] ?: run {
                val native = row.nativeId()
                val assigned = row.recordId(native)
                if (native != null && assigned != native) moved[native] = row.clientId
                if (assigned.toString() != row.clientId) newAliases[row.clientId] = assigned
                assigned
            }
            row.fields["stream_id"] = stream
            row.fields["record_id"] = id
            id
        }
        requireUploadRow(incoming.size == rows.size) { "Duplicate storage record ID" }
        // A legacy ID can legitimately carry a different clock on first use. Before
        // assigning its alias, probe just those UUIDs under the stream lock. Otherwise
        // a retry moving a native ID to another millisecond could insert a second row.
        if (moved.isNotEmpty()) {
            val reused = query("""
                SELECT record_id FROM public.$table WHERE stream_id = ? AND record_id = ANY(?)
            """, stream, moved.keys.toTypedArray()) {
                RejectedUploadRow(moved.getValue(it.getObject(1, UUID::class.java)), UploadRowRejectionReason.CONTENT_DIFFERS)
            }
            if (reused.isNotEmpty()) throw UploadRowRejectedException("Stored record differs", rejectedRows = reused)
        }
        return incoming
    }

    private fun checkDiagnosticIds(stream: Long, source: String, table: String, payload: String, ids: Set<UUID>) {
        if (source == IOS_DIAGNOSTICS && table == UploadDiagnosticsUploadService.TABLE) checkStoredIntervals(payload)
        if (table == "release_spans" || source == IOS_DIAGNOSTICS) {
            val other = if (table == "release_spans") UploadDiagnosticsUploadService.TABLE else "release_spans"
            val reused = query("SELECT record_id FROM public.$other WHERE stream_id = ? AND record_id = ANY(?)",
                stream, ids.toTypedArray()) {
                RejectedUploadRow(it.getString(1), UploadRowRejectionReason.CONTENT_DIFFERS)
            }
            if (reused.isNotEmpty()) throw UploadRowRejectedException("Diagnostic identity reused", rejectedRows = reused)
        }
    }

    private fun checkReplays(
        table: String, fields: Set<String>, payload: String, incoming: Map<UUID, IngestRow>, androidDiagnostics: Boolean,
    ): Map<UUID, Boolean> {
        val existing = if (table == "ios_screen_time_captures") {
            matchScreenTime(payload, fields)
        } else {
            val comparison = if (androidDiagnostics) DIAGNOSTIC_MATCH else recordMatch(table, fields)
            query("""
                SELECT r.record_id, $comparison,
                       c.client_id
                FROM json_populate_recordset(NULL::public.$table, ?::json) i
                JOIN public.$table r USING (stream_id, record_id)
                LEFT JOIN client_record_ids c USING (stream_id, record_id)
                LEFT JOIN public.export_historical_ids h USING (stream_id, record_id)
                JOIN public.builds submitted ON submitted.build_id = i.build_id
            """, payload) {
                val id = it.getObject(1, UUID::class.java)
                val client = it.getString(3) ?: id.toString()
                id to (it.getBoolean(2) && incoming.getValue(id).clientId == client)
            }.toMap()
        }
        val conflicts = existing.filterValues { !it }.keys.map {
            RejectedUploadRow(incoming.getValue(it).clientId, UploadRowRejectionReason.CONTENT_DIFFERS)
        }
        if (conflicts.isNotEmpty()) throw UploadRowRejectedException("Stored record differs", rejectedRows = conflicts)
        if (incoming.values.any { it.replayOnly }) {
            val held = incoming.filter { (id, row) -> row.replayOnly && id !in existing }.values.map {
                RejectedUploadRow(it.clientId, UploadRowRejectionReason.CUTOFF_UNRESOLVED)
            }
            if (held.isNotEmpty()) throw UploadRowRejectedException("Unverified erasure operation", rejectedRows = held)
        }
        return existing
    }

    // Only the conversion ledger establishes V17 origin. Its build and clock offsets came from
    // independent evidence. Preserve those values and compare the original producer version.
    private fun recordMatch(table: String, fields: Set<String>): String {
        fun same(columns: Collection<String>, converted: Boolean = false): String {
            fun projection(alias: String) = columns.joinToString {
                if (converted && alias == "i" && it.endsWith("_at")) jdbcInstant(it) else "$alias.$it"
            }
            return "record_send(ROW(${projection("r")})) = record_send(ROW(${projection("i")}))"
        }
        val evidence = if (table == "android_usage_events") {
            // Released Android usage events contain the occurrence instant only.
            setOf("recorded_at", "recorded_ns", "zone_provenance")
        } else emptySet()
        val network = table == "ios_network_path_events"
        val clientFields = fields.filterNot { it == "build_id" || it.endsWith("offset_seconds") || it in evidence }
        return """
            CASE WHEN h.record_id IS NULL THEN ${same(fields)}
            ELSE h.client_id = c.client_id
             AND h.producer_version IS NOT DISTINCT FROM nullif(submitted.version, '')
             AND ${same(if (network) clientFields - "interfaces" else clientFields, converted = true)}
             ${if (network) "AND r.interfaces @> i.interfaces AND i.interfaces @> r.interfaces" else ""}
            END
        """
    }

    fun execute(sql: String, vararg args: Any?): Int = db.prepareStatement(sql).use { statement ->
        args.forEachIndexed { i, value -> statement.setObject(i + 1, value) }
        statement.executeUpdate()
    }

    fun <T> query(sql: String, vararg args: Any?, read: (ResultSet) -> T): List<T> =
        db.prepareStatement(sql).use { statement ->
            args.forEachIndexed { i, value -> statement.setObject(i + 1, value) }
            statement.executeQuery().use { result -> buildList { while (result.next()) add(read(result)) } }
        }

    companion object {
        // V17 may have kept a stale HTTP/error pair alongside a higher count. There is no
        // provenance to break such ties. Refuse the conflicting replay without rewriting it.
        // The Android wire event is one instant. Its count is cumulative and is the only
        // ordering signal for HTTP/error changes. Keep the original receipt, build and key.
        // Only a bound V17 diagnostic lost its residuals. Match at JDBC precision without
        // reconstructing those lost digits or changing the clocks on a count update.
        private val DIAGNOSTIC_MATCH = """
            (r.diagnostic_day, r.module_family, r.issue_code, r.capture_hold_reason)
            IS NOT DISTINCT FROM (i.diagnostic_day, i.module_family, i.issue_code, i.capture_hold_reason)
            AND CASE WHEN h.record_id IS NULL THEN
                (r.first_occurred_at, r.first_occurred_ns, r.last_occurred_at, r.last_occurred_ns) =
                (i.first_occurred_at, i.first_occurred_ns, i.last_occurred_at, i.last_occurred_ns)
            ELSE h.client_id = c.client_id AND r.first_occurred_ns = 0 AND r.last_occurred_ns = 0
                AND r.first_occurred_at = ${jdbcInstant("first_occurred_at")}
                AND r.last_occurred_at = ${jdbcInstant("last_occurred_at")}
            END
            AND (r.occurrence_count <> i.occurrence_count OR
                 (r.http_status, r.error_type) IS NOT DISTINCT FROM (i.http_status, i.error_type))
        """
        private const val MERGE_DIAGNOSTICS = """
            UPDATE public.upload_diagnostics r
            SET occurrence_count = i.occurrence_count, http_status = i.http_status, error_type = i.error_type
            FROM json_populate_recordset(NULL::public.upload_diagnostics, ?::json) i
            WHERE r.stream_id = i.stream_id AND r.record_id = i.record_id
              AND r.occurrence_count < i.occurrence_count
        """
        private val mapper = ObjectMappers.newJsonMapper()

        fun fromHttp(db: Connection, request: CollectionUploadRequest): StorageIngest {
            val http = checkNotNull((RequestContextHolder.getRequestAttributes() as? ServletRequestAttributes)?.request)
            val body = http.contentLength.takeIf { it >= 0 } ?: http.inputStream.readBytes().size
            return StorageIngest(db, request, body, http.getAttribute(MobileApiRequestFilter.WIRE_BYTES) as? Int ?: body)
        }
    }
}

// V17 bound OffsetDateTime via JDBC, rounding to the nearest microsecond.
// Compare residual nanoseconds separately when the conversion has evidence for them.
private fun jdbcInstant(column: String): String =
    "(i.$column + CASE WHEN i.${column.removeSuffix("_at")}_ns >= 500 THEN interval '1 microsecond' ELSE interval '0' END)"

internal class IngestRow(
    val clientId: String,
    recorded: OffsetDateTime,
    val first: OffsetDateTime = recorded,
    private val identity: OffsetDateTime = recorded,
    val replayOnly: Boolean = false,
) {
    val fields = linkedMapOf<String, Any?>()
    var screenLabels: Map<String, Any?>? = null

    init {
        clock("recorded", recorded)
    }

    fun clock(name: String, time: OffsetDateTime?, offset: Boolean = true) {
        requireUploadRow(time == null || time.year in 1..9999) { "Timestamp outside supported range" }
        fields["${name}_at"] = time?.truncatedTo(MICROS)?.toString()
        fields["${name}_ns"] = time?.nano?.rem(1000)
        if (offset) fields[if (name == "recorded") "offset_seconds" else "${name}_offset_seconds"] = time?.offset?.totalSeconds
    }

    fun nativeId(): UUID? = runCatching { UUID.fromString(clientId) }.getOrNull()
        ?.takeIf { it.version() == 7 && it.variant() == 2 }

    fun recordId(original: UUID? = nativeId()): UUID {
        val millis = identity.toInstant().toEpochMilli().coerceAtLeast(0)
        if (original != null && original.mostSignificantBits ushr 16 == millis) return original
        // Only the phone has the enrollment key. Keep old client keys as aliases for these random v7 IDs.
        val random = UUID.randomUUID()
        return UUID((millis shl 16) or 0x7000L or (random.mostSignificantBits and 0xfff), random.leastSignificantBits)
    }
}
