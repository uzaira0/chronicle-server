package com.openlattice.chronicle.storage

import com.geekbeast.postgres.PostgresColumnDefinition
import com.openlattice.chronicle.util.processClockEstimate
import com.openlattice.chronicle.util.serverClocksDisagree
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import java.sql.Connection
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 *
 * @author Matthew Tamayo-Rios &lt;matthew@openlattice.com&gt;
 */
public fun odtFromUsageEventColumn(value: Any?): OffsetDateTime? {
    if (value == null) return null
    return when (value) {
        is String -> OffsetDateTime.parse(value)
        is OffsetDateTime -> value
        else -> throw UnsupportedOperationException("${value.javaClass.canonicalName} is not a supported date time class.")
    }
}

public fun zdtFromAndroidColumns(value: Any?, timezone: String): ZonedDateTime? =
    odtFromUsageEventColumn(value)?.let { it.atZoneSameInstant(zoneOrOffset(timezone, it)) }

/** A stored zone id as a zone, or [at]'s own offset when this server's zone data does not know the id. */
public fun zoneOrOffset(timezone: String?, at: OffsetDateTime): ZoneId =
    timezone?.let { runCatching { ZoneId.of(it) }.getOrNull() } ?: at.offset

/**
 * A capture boundary is stamped by PostgreSQL. Compare its statement clock with the process clock; the
 * transaction timestamp only says how long the boundary transaction waited (for example on a lock).
 */
internal fun captureClockDisputed(connection: Connection): Boolean =
    connection.prepareStatement("SELECT clock_timestamp()").use { statement ->
        statement.executeQuery().use { rows ->
            check(rows.next())
            serverClocksDisagree(rows.getObject(1, OffsetDateTime::class.java), processClockEstimate())
        }
    }

internal fun reflectedPostgresColumns(
    owner: Class<*>,
    inaccessible: (Field, IllegalAccessException) -> Unit,
): List<PostgresColumnDefinition> = (owner.fields.asList() + owner.declaredFields)
    .filter { Modifier.isStatic(it.modifiers) && Modifier.isFinal(it.modifiers) }
    .filter { PostgresColumnDefinition::class.java.isAssignableFrom(it.type) }
    .mapNotNull { field ->
        try {
            field[null] as PostgresColumnDefinition
        } catch (error: IllegalAccessException) {
            inaccessible(field, error)
            null
        }
    }
