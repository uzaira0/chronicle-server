package com.openlattice.chronicle.services.upload

import com.geekbeast.mappers.mappers.ObjectMappers
import com.openlattice.chronicle.observability.ChronicleMetrics
import com.openlattice.chronicle.storage.StorageLayout
import com.openlattice.chronicle.storage.StorageResolver
import com.openlattice.chronicle.storage.rls.RLSRequestContext
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import org.slf4j.LoggerFactory

/**
 * Keeps a study-visible record of uploads the server refused as a whole request, which reach no table and no phone
 * counter: an entry for the device and route in an open participant alert (`chronicle_record_upload_refusal`),
 * resolved when the same device's next request on that route is accepted.
 *
 * Only values the server made are stored: the route template, a refusal code, an error id, and the app build and
 * release names after [appBuild] and the release parser accepted them. Never a body, a header as sent, or a message.
 * A failure to record never changes the answer the phone gets.
 */
internal class UploadRefusalRecorder(private val storage: StorageResolver) {
    /** The device a request authenticated as: the participant's enrollment and the server-made id of that phone. */
    data class Device(val studyId: UUID, val participantId: String, val randomDeviceId: UUID)

    private data class Open(val device: Device, val kind: String, val route: String?)

    private val open = ConcurrentHashMap.newKeySet<Open>()
    @Volatile private var loaded = false
    @Volatile private var loadAgainAt: Long? = null

    /** The app needs a newer server release than [serverRelease]; the request was answered before its body was read. */
    fun serverUpdateRequired(device: Device?, appBuild: String?, minServerRelease: String, serverRelease: String) {
        ChronicleMetrics.uploadRequestsRefused.labels(SERVER_UPDATE_REQUIRED).inc()
        if (device == null) return
        record(Open(device, SERVER_UPDATE_REQUIRED, null), buildMap {
            put("device", device.randomDeviceId.toString())
            appBuild?.let { put("app_build", it) }
            put("min_server_release", minServerRelease)
            put("server_release", serverRelease)
        })
    }

    /** An upload on [route] answered 400 for the request as a whole. */
    fun uploadRefused(device: Device, route: String, code: String, errorId: String?, appBuild: String?) {
        ChronicleMetrics.uploadRequestsRefused.labels(code).inc()
        record(Open(device, UPLOAD_REQUEST_REFUSED, route), buildMap {
            put("device", device.randomDeviceId.toString())
            put("route", route)
            put("code", code)
            errorId?.let { put("error_id", it) }
            appBuild?.let { put("app_build", it) }
        })
    }

    /** A request from [device] named a release this server can serve. */
    fun serverCanServe(device: Device) = resolve(Open(device, SERVER_UPDATE_REQUIRED, null))

    /** An upload from [device] on [route] was accepted. */
    fun uploadAccepted(device: Device, route: String) = resolve(Open(device, UPLOAD_REQUEST_REFUSED, route))

    private fun record(entry: Open, detail: Map<String, String>) {
        runCatching {
            inStorage { connection ->
                connection.prepareStatement("SELECT public.chronicle_record_upload_refusal(?, ?, ?, ?::jsonb)").use {
                    it.setObject(1, entry.device.studyId)
                    it.setString(2, entry.device.participantId)
                    it.setString(3, entry.kind)
                    it.setString(4, ObjectMappers.getJsonMapper().writeValueAsString(detail))
                    it.executeQuery().use { rows -> if (rows.next() && rows.getBoolean(1)) open.add(entry) }
                }
            }
        }.onFailure { log.warn("Could not record a refused upload request ({})", it.javaClass.simpleName) }
    }

    private fun resolve(entry: Open) {
        if (!knowsOpenEntries() || entry !in open) return
        runCatching {
            inStorage { connection ->
                connection.prepareStatement("SELECT public.chronicle_resolve_upload_refusal(?, ?, ?, ?, ?)").use {
                    it.setObject(1, entry.device.studyId)
                    it.setString(2, entry.device.participantId)
                    it.setString(3, entry.kind)
                    it.setObject(4, entry.device.randomDeviceId)
                    it.setString(5, entry.route)
                    it.execute()
                }
                open.remove(entry)
            }
        }.onFailure { log.warn("Could not resolve a refused upload request ({})", it.javaClass.simpleName) }
    }

    /** Entries opened before this process started still resolve: read them once, and again after a failed read. */
    private fun knowsOpenEntries(): Boolean {
        if (loaded) return true
        if (loadAgainAt?.let { System.nanoTime() - it < 0 } == true) return false
        synchronized(this) {
            if (loaded) return true
            runCatching {
                inStorage { connection ->
                    connection.prepareStatement(OPEN_ENTRIES).use { statement ->
                        statement.executeQuery().use { rows ->
                            while (rows.next()) {
                                open.add(Open(Device(rows.getObject(1, UUID::class.java), rows.getString(2),
                                    UUID.fromString(rows.getString(5))), rows.getString(3), rows.getString(4)))
                            }
                        }
                    }
                }
                loaded = true
            }.onFailure {
                loadAgainAt = System.nanoTime() + RELOAD_AFTER_NANOS
                log.warn("Could not read open refused upload requests ({})", it.javaClass.simpleName)
            }
        }
        return loaded
    }

    /** Runs [work] as trusted background work; a database without the alert tables records nothing. */
    private fun inStorage(work: (java.sql.Connection) -> Unit) {
        RLSRequestContext.withSystemContext {
            storage.getPlatformStorage().connection.use { connection ->
                if (StorageLayout.isModern(connection)) work(connection)
            }
        }
    }

    internal companion object {
        const val SERVER_UPDATE_REQUIRED = "SERVER_UPDATE_REQUIRED"
        const val UPLOAD_REQUEST_REFUSED = "UPLOAD_REQUEST_REFUSED"
        /** Code recorded for a body the server could not read; the reply to the phone carries no code for it. */
        const val BODY_UNREADABLE = "BODY_UNREADABLE"
        /** Code recorded for a 400 whose handler named none. */
        const val BAD_REQUEST = "BAD_REQUEST"

        private const val RELOAD_AFTER_NANOS = 60_000_000_000L
        private val APP_BUILD = Regex("(android|ios)/[0-9]{1,12}")
        private val log = LoggerFactory.getLogger(UploadRefusalRecorder::class.java)

        private const val OPEN_ENTRIES = """
            SELECT a.study_id, a.participant_id, a.kind, d.value->>'route', d.value->>'device'
            FROM public.participant_alerts a CROSS JOIN LATERAL jsonb_array_elements(a.details) d
            WHERE a.cleared_at IS NULL AND a.kind IN ('$SERVER_UPDATE_REQUIRED', '$UPLOAD_REQUEST_REFUSED')
        """

        /** The `X-Chronicle-App-Build` value when it has the documented shape, otherwise nothing. */
        fun appBuild(header: String?): String? = header?.takeIf { it.length <= 32 && APP_BUILD.matches(it) }
    }
}
