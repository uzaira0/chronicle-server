package com.openlattice.chronicle.storage

import java.sql.Connection

// Only fixed study SQL is translated. Values are bound separately on the same connection.
internal fun modernStudySql(sql: String): String = sql
    .replace(Regex("""\blat\b"""), "latitude")
    .replace(Regex("""\blon\b"""), "longitude")
    .replace("study_deletion_schedule", "study_deletion_schedules")
    .replace("delete_after", "delete_after_at")
    .replace("study_ends", "study_ends_at")
    .replace("data_expires", "data_expires_at")

internal fun Connection.prepareStudyStatement(sql: String) =
    prepareStatement(if (StorageLayout.isModern(this)) modernStudySql(sql) else sql)

// ResultSetAdapters.study reads the original labels on both layouts.
internal const val MODERN_STUDY_COLUMNS = "studies.*, studies.latitude AS lat, studies.longitude AS lon"
