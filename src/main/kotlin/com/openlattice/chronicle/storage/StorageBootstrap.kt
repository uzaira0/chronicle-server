package com.openlattice.chronicle.storage

import java.sql.Statement

internal fun storageSql(path: String): String =
    checkNotNull(StorageLayout::class.java.getResource("/db/$path")) { "Missing $path" }.readText()

internal fun Statement.installStorageBaseline() {
    storageSql("storage-bootstrap/storage.list").lineSequence().filter(String::isNotBlank).forEach {
        execute(storageSql(it))
    }
}
