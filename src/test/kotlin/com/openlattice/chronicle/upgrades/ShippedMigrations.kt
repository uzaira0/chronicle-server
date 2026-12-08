package com.openlattice.chronicle.upgrades

import java.io.File

/** Versioned SQL migrations the server ships; tests count them instead of assuming V1 alone. */
internal val shippedMigrationCount: Int =
    checkNotNull(File("src/main/resources/db/migration").listFiles()) { "migration directory missing" }
        .count { Regex("""V\d+__.+\.sql""").matches(it.name) }

/** Shipped migrations with a version above [version]: what an install stopped at [version] applies on upgrade. */
internal fun shippedMigrationsAfter(version: Int): Int =
    checkNotNull(File("src/main/resources/db/migration").listFiles()) { "migration directory missing" }
        .mapNotNull { Regex("""V(\d+)__.+\.sql""").matchEntire(it.name)?.groupValues?.get(1)?.toInt() }
        .count { it > version }

/** The highest version the server ships: where a complete migration leaves the schema. */
internal val latestShippedVersion: Int =
    checkNotNull(File("src/main/resources/db/migration").listFiles()) { "migration directory missing" }
        .mapNotNull { Regex("""V(\d+)__.+\.sql""").matchEntire(it.name)?.groupValues?.get(1)?.toInt() }
        .max()
