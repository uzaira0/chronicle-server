package com.openlattice.chronicle.storage

import com.geekbeast.postgres.PostgresColumnDefinition
import com.geekbeast.postgres.PostgresDatatype
import com.geekbeast.postgres.PostgresTableDefinition
import com.openlattice.chronicle.collection.IosCollectionSource

/**
 * One iOS source's table: the columns its rows carry and the column holding each row's first observed instant (what
 * the erasure cutoff, the export range and the retention window judge a row by).
 */
public class IosSourceTable internal constructor(
    public val source: IosCollectionSource,
    /** Columns of the source's own record fields, in upload order, between the shared identity and trailer columns. */
    public val recordColumns: List<PostgresColumnDefinition>,
    public val observedAt: PostgresColumnDefinition,
) {
    public val definition: PostgresTableDefinition =
        (IosSourceTables.IDENTITY_COLUMNS + recordColumns + IosSourceTables.TRAILER_COLUMNS)
            .fold(PostgresTableDefinition(checkNotNull(source.table) { "${source.id} has no table" })) { table, column ->
                table.addColumns(column)
            }

    public val name: String get() = definition.name
}

/**
 * The tables of the iOS sources other than ios_screen_time, which V11 creates with their constraints, row security and
 * deletion guards. They are not rhizome-registered: the migration is their only definition, and these column lists
 * (checked against the migrated schema in tests) serve the upload services and the exports. Table names come from the
 * generated [IosCollectionSource.table].
 */
public object IosSourceTables {
    @JvmField public val RECORD_ID: PostgresColumnDefinition = PostgresColumnDefinition("record_id", PostgresDatatype.UUID).notNull()
    /** The device time of the row with its offset as captured (stored as the instant). */
    @JvmField public val RECORDED_AT: PostgresColumnDefinition =
        PostgresColumnDefinition("recorded_at", PostgresDatatype.TIMESTAMPTZ).notNull()

    @JvmField public val KIND: PostgresColumnDefinition = PostgresColumnDefinition("kind", PostgresDatatype.TEXT).notNull()
    @JvmField public val STATE: PostgresColumnDefinition = PostgresColumnDefinition("state", PostgresDatatype.TEXT).notNull()
    @JvmField public val OBSERVED_BY: PostgresColumnDefinition = PostgresColumnDefinition("observed_by", PostgresDatatype.TEXT)

    @JvmField public val START_DATE: PostgresColumnDefinition =
        PostgresColumnDefinition("start_date", PostgresDatatype.TIMESTAMPTZ).notNull()
    @JvmField public val CONFIDENCE: PostgresColumnDefinition = PostgresColumnDefinition("confidence", PostgresDatatype.TEXT).notNull()
    @JvmField public val STATIONARY: PostgresColumnDefinition = PostgresColumnDefinition("stationary", PostgresDatatype.BOOLEAN).notNull()
    @JvmField public val WALKING: PostgresColumnDefinition = PostgresColumnDefinition("walking", PostgresDatatype.BOOLEAN).notNull()
    @JvmField public val RUNNING: PostgresColumnDefinition = PostgresColumnDefinition("running", PostgresDatatype.BOOLEAN).notNull()
    @JvmField public val AUTOMOTIVE: PostgresColumnDefinition = PostgresColumnDefinition("automotive", PostgresDatatype.BOOLEAN).notNull()
    @JvmField public val CYCLING: PostgresColumnDefinition = PostgresColumnDefinition("cycling", PostgresDatatype.BOOLEAN).notNull()
    @JvmField public val UNKNOWN: PostgresColumnDefinition = PostgresColumnDefinition("unknown", PostgresDatatype.BOOLEAN).notNull()

    @JvmField public val BIN_START: PostgresColumnDefinition = PostgresColumnDefinition("bin_start", PostgresDatatype.TIMESTAMPTZ).notNull()
    @JvmField public val BIN_END: PostgresColumnDefinition = PostgresColumnDefinition("bin_end", PostgresDatatype.TIMESTAMPTZ).notNull()
    @JvmField public val STEPS: PostgresColumnDefinition = PostgresColumnDefinition("steps", PostgresDatatype.BIGINT).notNull()
    @JvmField public val DISTANCE_METERS: PostgresColumnDefinition = PostgresColumnDefinition("distance_meters", PostgresDatatype.DOUBLE)
    @JvmField public val FLOORS_ASCENDED: PostgresColumnDefinition = PostgresColumnDefinition("floors_ascended", PostgresDatatype.INTEGER)
    @JvmField public val FLOORS_DESCENDED: PostgresColumnDefinition = PostgresColumnDefinition("floors_descended", PostgresDatatype.INTEGER)
    /** Seconds per meter (CMPedometerData.averageActivePace). */
    @JvmField public val AVERAGE_ACTIVE_PACE: PostgresColumnDefinition =
        PostgresColumnDefinition("average_active_pace", PostgresDatatype.DOUBLE)

    /** UIDevice.batteryLevel in 0..1; null when iOS reports the level unknown. */
    @JvmField public val LEVEL: PostgresColumnDefinition = PostgresColumnDefinition("level", PostgresDatatype.DOUBLE)
    /** Null only on rows V11 moved from battery_telemetry that recorded none. */
    @JvmField public val LOW_POWER_MODE: PostgresColumnDefinition = PostgresColumnDefinition("low_power_mode", PostgresDatatype.BOOLEAN)

    @JvmField public val STATUS: PostgresColumnDefinition = PostgresColumnDefinition("status", PostgresDatatype.TEXT).notNull()
    @JvmField public val INTERFACES: PostgresColumnDefinition = PostgresColumnDefinition("interfaces", PostgresDatatype.TEXT_ARRAY).notNull()
    @JvmField public val IS_EXPENSIVE: PostgresColumnDefinition = PostgresColumnDefinition("is_expensive", PostgresDatatype.BOOLEAN).notNull()
    @JvmField public val IS_CONSTRAINED: PostgresColumnDefinition =
        PostgresColumnDefinition("is_constrained", PostgresDatatype.BOOLEAN).notNull()

    @JvmField public val WINDOW_START: PostgresColumnDefinition =
        PostgresColumnDefinition("window_start", PostgresDatatype.TIMESTAMPTZ).notNull()
    @JvmField public val WINDOW_SECONDS: PostgresColumnDefinition = PostgresColumnDefinition("window_seconds", PostgresDatatype.INTEGER).notNull()
    /** JSON array of {identifier, confidence}, one per SNClassifierIdentifier.version1 label. */
    @JvmField public val LABELS: PostgresColumnDefinition = PostgresColumnDefinition("labels", PostgresDatatype.JSONB).notNull()

    @JvmField public val PROMPTED_AT: PostgresColumnDefinition = PostgresColumnDefinition("prompted_at", PostgresDatatype.TIMESTAMPTZ).notNull()
    @JvmField public val ANSWERED_AT: PostgresColumnDefinition = PostgresColumnDefinition("answered_at", PostgresDatatype.TIMESTAMPTZ)
    /** The Shared Device Use answer string; null while the prompt is unanswered. */
    @JvmField public val ANSWER: PostgresColumnDefinition = PostgresColumnDefinition("answer", PostgresDatatype.TEXT)
    @JvmField public val PROMPT_TRIGGER: PostgresColumnDefinition = PostgresColumnDefinition("prompt_trigger", PostgresDatatype.TEXT).notNull()
    @JvmField public val THRESHOLD_MINUTES: PostgresColumnDefinition = PostgresColumnDefinition("threshold_minutes", PostgresDatatype.INTEGER)

    /** Who and which row: the participant's device and the phone's row id. */
    public val IDENTITY_COLUMNS: List<PostgresColumnDefinition> = listOf(
        PostgresColumns.STUDY_ID, PostgresColumns.PARTICIPANT_ID, PostgresColumns.RANDOM_DEVICE_ID, RECORD_ID, RECORDED_AT,
        PostgresColumns.SENSOR_TIMEZONE,
    )

    /** The collector version recorded at capture, then the server's receipt time. */
    public val TRAILER_COLUMNS: List<PostgresColumnDefinition> = listOf(PostgresColumns.PRODUCER_VERSION, PostgresColumns.UPLOADED_AT)

    @JvmField public val SCREEN_STATE: IosSourceTable =
        IosSourceTable(IosCollectionSource.SCREEN_STATE, listOf(KIND, STATE, OBSERVED_BY), RECORDED_AT)
    @JvmField public val MOTION_ACTIVITY: IosSourceTable = IosSourceTable(
        IosCollectionSource.MOTION_ACTIVITY,
        listOf(START_DATE, CONFIDENCE, STATIONARY, WALKING, RUNNING, AUTOMOTIVE, CYCLING, UNKNOWN),
        START_DATE,
    )
    @JvmField public val PEDOMETER: IosSourceTable = IosSourceTable(
        IosCollectionSource.PEDOMETER,
        listOf(BIN_START, BIN_END, STEPS, DISTANCE_METERS, FLOORS_ASCENDED, FLOORS_DESCENDED, AVERAGE_ACTIVE_PACE),
        BIN_START,
    )
    @JvmField public val BATTERY: IosSourceTable =
        IosSourceTable(IosCollectionSource.BATTERY, listOf(LEVEL, STATE, LOW_POWER_MODE, OBSERVED_BY), RECORDED_AT)
    @JvmField public val NETWORK_PATH: IosSourceTable = IosSourceTable(
        IosCollectionSource.NETWORK_PATH, listOf(STATUS, INTERFACES, IS_EXPENSIVE, IS_CONSTRAINED), RECORDED_AT,
    )
    @JvmField public val SOUND_CLASSIFICATION: IosSourceTable = IosSourceTable(
        IosCollectionSource.SOUND_CLASSIFICATION, listOf(WINDOW_START, WINDOW_SECONDS, LABELS), WINDOW_START,
    )
    @JvmField public val USER_IDENTIFICATION: IosSourceTable = IosSourceTable(
        IosCollectionSource.USER_IDENTIFICATION,
        listOf(PROMPTED_AT, ANSWERED_AT, ANSWER, PROMPT_TRIGGER, THRESHOLD_MINUTES),
        PROMPTED_AT,
    )

    /** Every iOS source table V11 creates, by source. */
    public val BY_SOURCE: Map<IosCollectionSource, IosSourceTable> = listOf(
        SCREEN_STATE, MOTION_ACTIVITY, PEDOMETER, BATTERY, NETWORK_PATH, SOUND_CLASSIFICATION, USER_IDENTIFICATION,
    ).associateBy { it.source }

    init {
        // Every active iOS source with a table has one here, except Screen Time (its own envelope table) and Chronicle
        // Diagnostics (rows of upload_diagnostics, written through the diagnostics envelope).
        val expected = IosCollectionSource.activeSources.filter {
            it.table != null && it != IosCollectionSource.SCREEN_TIME && it != IosCollectionSource.CHRONICLE_DIAGNOSTICS
        }
        check(BY_SOURCE.keys == expected.toSet()) { "iOS source tables do not match the generated iOS sources" }
    }
}
