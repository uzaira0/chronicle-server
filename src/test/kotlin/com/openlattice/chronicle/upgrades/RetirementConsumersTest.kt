package com.openlattice.chronicle.upgrades

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/** A changed consumer list requires reviewing the retirement decision, even on an empty installation. */
class RetirementConsumersTest {
    @Test fun checkServiceDependencies() {
        val references = mapOf(
            "audit_buffer" to "audit_buffer|buildInsertAuditBufferEvents",
            "upload_buffer" to "upload_buffer|getMoveSql|AndroidSensorRejected",
            "chronicle_usage_stats" to "chronicle_usage_stats",
            "base_long_ids" to "base_long_ids|LongIdsMapstore|long_ids",
            "id_gen" to "id_gen|id_generation|IdGenerationMapstore",
            "webhook_deliveries" to "response_body",
        ).mapValues { Regex("\\b(${it.value})\\b", RegexOption.IGNORE_CASE) }
        val found = mutableSetOf<String>()
        File("src/main").walkTopDown().filter { it.extension in setOf("java", "kt") }.forEach { file ->
            val text = file.readLines().joinToString("\n") { it.substringBefore("//") }
            for ((table, regex) in references) {
                if (regex.containsMatchIn(text)) found.add("$table:${file.nameWithoutExtension}")
            }
        }
        val sql = File("src/main/resources/db/storage-preflight/retirement.sql").readText()
        val blocked = Regex("'([a-z_]+):([A-Za-z,]+)'").findAll(sql).flatMap { match ->
            match.groupValues[2].split(',').map { "${match.groupValues[1]}:$it" }
        }.toSet()
        assertEquals(found, blocked)
    }
}
