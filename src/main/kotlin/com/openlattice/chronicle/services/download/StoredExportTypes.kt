package com.openlattice.chronicle.services.download

import com.openlattice.chronicle.storage.ChroniclePostgresTables
import com.openlattice.chronicle.services.studies.StudyManager
import com.openlattice.chronicle.study.StudyFeature
import com.openlattice.chronicle.study.ParticipantDataType
import com.openlattice.chronicle.study.StudySettings
import org.springframework.stereotype.Service
import java.util.UUID

public data class StudyExportAvailability(val dataTypes: List<ParticipantDataType>, val timeUseDiary: Boolean)

/** Export discovery follows stored rows, independently of today's collection switches. */
@Service
public class StoredExportTypes(private val storedData: StoredDataRepository, private val studies: StudyManager) {
    public fun availability(studyId: UUID): StudyExportAvailability {
        val study = studies.getStudy(studyId)
        val modules = study.modules
        // The Original Chronicle file exists only for a study with the switch on.
        val offered = ParticipantDataType.entries.filter {
            it != ParticipantDataType.AndroidOriginalChronicleUsage || StudySettings(study.settings).originalChronicle()
        }
        val types = if (StudyFeature.CHRONICLE_DATA_COLLECTION in modules) offered else {
            offered.filter { type ->
                type in ALWAYS_LISTED || rowsFor(type).let { rows ->
                    storedData.hasRows(studyId, rows.table, rows.eventStorage)
                }
            }
        }
        return StudyExportAvailability(
            dataTypes = types,
            timeUseDiary = StudyFeature.TIME_USE_DIARY in modules ||
                storedData.hasRows(studyId, ChroniclePostgresTables.TIME_USE_DIARY_SUBMISSIONS),
        )
    }

    private companion object {
        /** Diagnostics are offered before any arrive; the server's running record belongs to no study. */
        val ALWAYS_LISTED = setOf(ParticipantDataType.AndroidChronicleDiagnostics, ParticipantDataType.ServerAvailability)
    }

    /** The stored rows one export type reads; every export type names them, from [DataDownloadService.exportRows]. */
    internal fun rowsFor(type: ParticipantDataType): DataDownloadService.Companion.ExportRows =
        DataDownloadService.exportRows(type)
}
