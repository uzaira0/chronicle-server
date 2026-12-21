package com.openlattice.chronicle.services.download

import com.geekbeast.postgres.PostgresTableDefinition
import com.openlattice.chronicle.services.studies.StudyManager
import com.openlattice.chronicle.services.upload.UploadDiagnosticsUploadService
import com.openlattice.chronicle.storage.ChroniclePostgresTables
import com.openlattice.chronicle.storage.PostgresEventTables
import com.openlattice.chronicle.study.ParticipantDataType
import com.openlattice.chronicle.study.Study
import com.openlattice.chronicle.study.StudyFeature
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.whenever
import java.util.UUID

class StoredExportTypesTest {
    private val studyId = UUID.randomUUID()
    private val storedData = Mockito.mock(StoredDataRepository::class.java)
    private val studies = Mockito.mock(StudyManager::class.java)
    private val types = StoredExportTypes(storedData, studies)

    private fun study(vararg modules: StudyFeature) =
        Study(studyId = studyId, title = "Pilot", contact = "pi@example.org", modules = modules.associateWith { true })

    /** A study still collecting offers every export type, without probing storage. */
    @Test
    fun collectingStudyOffersEveryExportType() {
        whenever(studies.getStudy(studyId)).thenReturn(study(StudyFeature.CHRONICLE_DATA_COLLECTION, StudyFeature.APP_USAGE_SURVEY))

        val availability = types.availability(studyId)

        // The Original Chronicle file is offered only with its switch on; this study has it off.
        assertEquals(ParticipantDataType.entries - ParticipantDataType.AndroidOriginalChronicleUsage, availability.dataTypes)
        assertFalse(availability.timeUseDiary)
        Mockito.verify(storedData, Mockito.never()).hasRows(any(), any(), eq(true))
    }

    /**
     * The researcher switched collection off after the pilot. Export still offers exactly what was stored (usage
     * events in event storage and the combined file built from them, the daily survey in platform storage) plus
     * upload diagnostics and the server's downtime record, and nothing that has no rows.
     */
    @Test
    fun studyNoLongerCollectingOffersOnlyWhatWasStored() {
        whenever(studies.getStudy(studyId)).thenReturn(study())
        whenever(storedData.hasRows(any(), any(), any())).thenReturn(false)
        // The usage table the export itself reads (V13's stored columns), so the stub follows the export's owner.
        val usage = DataDownloadService.exportRows(ParticipantDataType.AndroidAppUsage)
        whenever(storedData.hasRows(eq(studyId), eq(usage.table), eq(usage.eventStorage))).thenReturn(true)
        whenever(storedData.hasRows(eq(studyId), eq(ChroniclePostgresTables.APP_USAGE_SURVEY), eq(false))).thenReturn(true)

        whenever(storedData.hasRows(eq(studyId), eq(ChroniclePostgresTables.ANDROID_SENSOR_DATA), eq(false))).thenReturn(true)
        val availability = types.availability(studyId)

        // Offered in the export list's own order.
        // The combined Android file reads the App Usage rows; the server's downtime record is always offered.
        val stored = setOf(ParticipantDataType.AndroidAppUsage, ParticipantDataType.AndroidCombinedUsage,
            ParticipantDataType.AndroidSensor, ParticipantDataType.AppUsageSurvey,
            ParticipantDataType.AndroidChronicleDiagnostics, ParticipantDataType.ServerAvailability)
        assertEquals(ParticipantDataType.entries.filter { it in stored }, availability.dataTypes)
        assertFalse(availability.timeUseDiary)
    }

    @Test
    fun storedDiarySubmissionsKeepTheDiaryExportAfterTheFeatureIsOff() {
        whenever(studies.getStudy(studyId)).thenReturn(study())
        whenever(storedData.hasRows(any(), any(), any())).thenReturn(false)
        whenever(storedData.hasRows(eq(studyId), eq(ChroniclePostgresTables.TIME_USE_DIARY_SUBMISSIONS), eq(false)))
            .thenReturn(true)

        assertTrue(types.availability(studyId).timeUseDiary)
    }

    /** Every exportable type names the table its rows live in; a new type without one fails here, not in an export. */
    @Test
    fun everyExportTypeNamesItsStorageTable() {
        val tables = ParticipantDataType.entries.associateWith { types.rowsFor(it).table.name }
        assertEquals(PostgresEventTables.CHRONICLE_USAGE_EVENTS.name, tables[ParticipantDataType.AndroidAppUsage])
        assertEquals(ChroniclePostgresTables.ANDROID_SENSOR_DATA.name, tables[ParticipantDataType.AndroidSensor])
        assertEquals(ChroniclePostgresTables.APP_USAGE_SURVEY.name, tables[ParticipantDataType.AppUsageSurvey])
        assertEquals(PostgresTableDefinition(UploadDiagnosticsUploadService.TABLE).name,
            tables[ParticipantDataType.AndroidChronicleDiagnostics])
        DataDownloadService.COLLECTION_EXPORTS.forEach { (type, export) -> assertEquals(export.table.name, tables[type]) }
    }

}
