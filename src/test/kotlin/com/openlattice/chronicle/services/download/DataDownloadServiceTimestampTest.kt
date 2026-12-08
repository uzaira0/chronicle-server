package com.openlattice.chronicle.services.download

import com.geekbeast.postgres.PostgresColumnDefinition
import com.geekbeast.postgres.PostgresDatatype
import com.openlattice.chronicle.storage.PostgresColumns
import com.openlattice.chronicle.study.ParticipantDataType
import com.openlattice.chronicle.storage.PostgresEventColumns
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.mockito.Mockito
import java.sql.ResultSet
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * Module-table and sensor exports must render timestamps in the row's own `timezone`, the
 * way the usage-event export already does, so one workbook does not mix `Z` and `-04:00`.
 */
class DataDownloadServiceTimestampTest {

    /** The columns the usage export reads: every stored column, the V13 device and receipt columns included. */
    private val usageColumns = DataDownloadService.exportRows(ParticipantDataType.AndroidUsageEvents).table.columns.toList()
    private val sampleTimestamp = PostgresColumnDefinition("sample_timestamp", PostgresDatatype.TIMESTAMPTZ)

    @Test
    fun usageRowsRetainRetryIdentityAndNullableText() {
        val rs = Mockito.mock(ResultSet::class.java)
        val id = "00000000-0000-4000-8000-000000000001"
        Mockito.`when`(rs.getString(PostgresEventColumns.CLIENT_EVENT_ID.name)).thenReturn(id)
        val row = DataDownloadService.usageEventRow(rs, usageColumns)
        assertEquals(id, row[PostgresEventColumns.CLIENT_EVENT_ID.name])
        org.junit.Assert.assertTrue(row.containsKey(PostgresEventColumns.ACTIVITY_CLASS.name))
        assertNull(row[PostgresEventColumns.ACTIVITY_CLASS.name])
    }

    @Test
    fun usageRowsKeepTheDeviceAndRereadFlagIndependentlyNullable() {
        val device = "00000000-0000-4000-8000-0000000000d1"
        fun row(device: String?, uncertain: Boolean?): Map<String, Any?> {
            val rs = Mockito.mock(ResultSet::class.java)
            Mockito.`when`(rs.getString(PostgresEventColumns.USAGE_RANDOM_DEVICE_ID.name)).thenReturn(device)
            Mockito.`when`(rs.getObject(PostgresEventColumns.UNCERTAIN_REREAD.name)).thenReturn(uncertain)
            return DataDownloadService.usageEventRow(rs, usageColumns)
        }
        val reread = PostgresEventColumns.UNCERTAIN_REREAD.name
        val deviceColumn = PostgresEventColumns.USAGE_RANDOM_DEVICE_ID.name
        // A current receipt, a receipt the phone could not be sure it had not sent before, a row stored before
        // the phone recorded the flag but after the server knew its device, and a fully historical row.
        assertEquals(mapOf(deviceColumn to device, reread to false), row(device, false).filterKeys { it in setOf(deviceColumn, reread) })
        assertEquals(mapOf(deviceColumn to device, reread to true), row(device, true).filterKeys { it in setOf(deviceColumn, reread) })
        assertEquals(mapOf(deviceColumn to device, reread to null), row(device, null).filterKeys { it in setOf(deviceColumn, reread) })
        assertEquals(mapOf(deviceColumn to null, reread to null), row(null, null).filterKeys { it in setOf(deviceColumn, reread) })
    }

    @Test
    fun timestampsRenderInTheRowTimezone() {
        val rs = Mockito.mock(ResultSet::class.java)
        Mockito.`when`(rs.getString(PostgresColumns.SENSOR_TIMEZONE.name)).thenReturn("America/Santiago")
        val stored = OffsetDateTime.of(2026, 9, 3, 22, 59, 34, 0, ZoneOffset.UTC)
        Mockito.`when`(rs.getObject("sample_timestamp", OffsetDateTime::class.java))
            .thenReturn(stored)
        Mockito.`when`(rs.getObject(PostgresEventColumns.TIMESTAMP.name, OffsetDateTime::class.java)).thenReturn(stored)

        val zone = DataDownloadService.rowZone(rs, listOf(sampleTimestamp, PostgresColumns.SENSOR_TIMEZONE))
        val rendered = DataDownloadService.localizedTimestamp(rs, sampleTimestamp, zone)

        assertEquals(ZoneId.of("America/Santiago"), zone)
        // America/Santiago is on standard time (-04:00) on 2026-09-03.
        assertEquals("2026-09-03T18:59:34-04:00", rendered.toString())
        assertEquals(rendered, DataDownloadService.usageEventRow(rs, usageColumns)[PostgresEventColumns.TIMESTAMP.name])
    }

    @Test
    fun tablesWithoutTimezoneOrWithBadZoneKeepTheStoredOffset() {
        val rs = Mockito.mock(ResultSet::class.java)
        Mockito.`when`(rs.getString(PostgresColumns.SENSOR_TIMEZONE.name)).thenReturn("Not/AZone")
        val stored = OffsetDateTime.of(2026, 9, 3, 22, 59, 34, 0, ZoneOffset.UTC)
        Mockito.`when`(rs.getObject("sample_timestamp", OffsetDateTime::class.java)).thenReturn(stored)

        assertNull(DataDownloadService.rowZone(rs, listOf(sampleTimestamp)))
        assertNull(DataDownloadService.rowZone(rs, listOf(sampleTimestamp, PostgresColumns.SENSOR_TIMEZONE)))
        assertEquals(stored, DataDownloadService.localizedTimestamp(rs, sampleTimestamp, null))
        Mockito.`when`(rs.getObject("sample_timestamp", OffsetDateTime::class.java)).thenReturn(null)
        assertEquals("", DataDownloadService.localizedTimestamp(rs, sampleTimestamp, null))
    }
}
