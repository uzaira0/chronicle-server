package com.openlattice.chronicle.storage

import java.sql.Statement

internal fun storageSql(path: String): String =
    checkNotNull(StorageLayout::class.java.getResource("/db/$path")) { "Missing $path" }.readText()

internal fun Statement.installStorageBaseline() {
    storageSql("storage-bootstrap/storage.list").lineSequence().filter(String::isNotBlank).forEach {
        execute(storageSql(it))
    }
}

// Receipts and purge counts use the same record tables as the packaged export views,
// without joining labels and metadata that are only needed for a download.
private val recordTables by lazy {
    val views = storageSql("storage/V9_3__export_projections.sql")
    Regex("""CREATE VIEW public\.export_(\w+) WITH[^;]+?FROM public\.(\w+) t\nJOIN public\.streams""")
        .findAll(views).associate { it.groupValues[1] to it.groupValues[2] }
}

internal fun recordTable(export: String): String = recordTables.getValue(export)
