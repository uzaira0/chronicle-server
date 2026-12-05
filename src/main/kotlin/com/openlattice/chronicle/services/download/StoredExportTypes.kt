package com.openlattice.chronicle.services.download

import com.openlattice.chronicle.storage.ChroniclePostgresTables
import com.openlattice.chronicle.services.studies.StudyManager
import com.openlattice.chronicle.study.StudyFeature
import com.openlattice.chronicle.study.ParticipantDataType
import org.springframework.stereotype.Service
import java.util.UUID

public data class StudyExportAvailability(val dataTypes: List<ParticipantDataType>, val timeUseDiary: Boolean)

/** Export discovery follows stored rows, independently of today's collection switches. */
@Service
public class StoredExportTypes(private val storedData: StoredDataRepository, private val studies: StudyManager) {
    public fun availability(studyId: UUID): StudyExportAvailability {
        val modules = studies.getStudy(studyId).modules
        val types = if (StudyFeature.CHRONICLE_DATA_COLLECTION in modules) ParticipantDataType.entries else {
            ParticipantDataType.entries.filter { type ->
                type == ParticipantDataType.AndroidUploadDiagnostics || rowsFor(type).let { rows ->
                    storedData.hasRows(studyId, rows.table, rows.eventStorage, rows.rowFilter)
                }
            }
        }
        return StudyExportAvailability(
            dataTypes = types,
            timeUseDiary = StudyFeature.TIME_USE_DIARY in modules ||
                storedData.hasRows(studyId, ChroniclePostgresTables.TIME_USE_DIARY_SUBMISSIONS),
        )
    }

    /** The stored rows one export type reads; every export type names them, from [DataDownloadService.exportRows]. */
    internal fun rowsFor(type: ParticipantDataType): DataDownloadService.Companion.ExportRows =
        DataDownloadService.exportRows(type)
}
