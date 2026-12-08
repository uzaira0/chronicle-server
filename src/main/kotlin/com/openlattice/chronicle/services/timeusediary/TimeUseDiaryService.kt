package com.openlattice.chronicle.services.timeusediary

import com.openlattice.chronicle.util.SqlFailures

import com.openlattice.chronicle.storage.ParticipantCollectionGate

import com.openlattice.chronicle.storage.StreamingReadTransaction
import com.openlattice.chronicle.storage.studyReadScope

import com.fasterxml.jackson.module.kotlin.readValue
import com.geekbeast.configuration.postgres.PostgresFlavor
import com.geekbeast.mappers.mappers.ObjectMappers
import com.geekbeast.postgres.PostgresArrays
import com.geekbeast.postgres.streams.BasePostgresIterable
import com.geekbeast.postgres.streams.PreparedStatementHolderSupplier
import com.openlattice.chronicle.converters.TimeUseDiaryPostgresDownloadWrapper
import com.openlattice.chronicle.ids.HazelcastIdGenerationService
import com.openlattice.chronicle.participants.ParticipantStats
import com.openlattice.chronicle.postgres.ResultSetAdapters
import com.openlattice.chronicle.services.studies.StudyService
import com.openlattice.chronicle.storage.ChroniclePostgresTables.Companion.TIME_USE_DIARY_SUBMISSIONS
import com.openlattice.chronicle.storage.ChroniclePostgresTables.Companion.TIME_USE_DIARY_SUMMARIZED
import com.openlattice.chronicle.storage.PostgresColumns.Companion.PARTICIPANT_ID
import com.openlattice.chronicle.storage.PostgresColumns.Companion.STUDY_ID
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SUBMISSION
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SUBMISSION_DATE
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SUBMISSION_ID
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SUMMARY_DATA
import com.openlattice.chronicle.storage.StorageResolver
import com.openlattice.chronicle.timeusediary.TimeUseDiaryColumnTitles
import com.openlattice.chronicle.timeusediary.TimeUseDiaryDownloadDataType
import com.openlattice.chronicle.timeusediary.TimeUseDiaryQuestionCodes
import com.openlattice.chronicle.study.StudySettings
import com.openlattice.chronicle.study.StudySettingType
import com.openlattice.chronicle.timeusediary.TimeUseDiarySettings
import com.openlattice.chronicle.timeusediary.TimeUseDiaryResponse
import com.openlattice.chronicle.timeusediary.TimeUseDiarySummarizedEntity
import com.openlattice.chronicle.util.LogSanitizer
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.time.LocalDate
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.*

/** Prefer the participant's diary day, then the earliest recorded activity, then the study-local submission day. */
internal fun tudDiaryDay(
    responses: List<TimeUseDiaryResponse>,
    submissionDate: OffsetDateTime,
    fallbackZone: () -> ZoneId = { submissionDate.offset },
): LocalDate = responses.firstOrNull { it.code == TimeUseDiaryQuestionCodes.ACTIVITY_DATE }?.response?.singleOrNull()
    ?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
    ?: responses.asSequence().filter { it.code == TimeUseDiaryQuestionCodes.PRIMARY_ACTIVITY }
        .mapNotNull { it.startDateTime }.minByOrNull { it.toInstant() }?.toLocalDate()
    ?: submissionDate.atZoneSameInstant(fallbackZone()).toLocalDate()

/** Resolve each instant using the study calendar's DST rules. */
internal fun tudSubmissionDay(submittedAt: OffsetDateTime, timeZone: java.time.ZoneId): LocalDate =
    submittedAt.atZoneSameInstant(timeZone).toLocalDate()

/**
 * @author Andrew Carter andrew@openlattice.com
 */
public open class TimeUseDiaryService(
    private val storageResolver: StorageResolver,
    private val idGenerationService: HazelcastIdGenerationService,
    private val studyService: StudyService
) : TimeUseDiaryManager {

    internal companion object {
        private val logger = LoggerFactory.getLogger(TimeUseDiaryService::class.java)
        private val mapper = ObjectMappers.getJsonMapper()
        private val timeAnswers = setOf(
            TimeUseDiaryQuestionCodes.DAY_START_TIME, TimeUseDiaryQuestionCodes.DAY_END_TIME,
            TimeUseDiaryQuestionCodes.BED_TIME_BEFORE_ACTIVITY_DAY, TimeUseDiaryQuestionCodes.WAKE_UP_TIME_AFTER_ACTIVITY_DAY,
            TimeUseDiaryQuestionCodes.TODAY_WAKEUP_TIME,
        )
        private val formatter = DateTimeFormatter.ofPattern("HH:mm") //24-hour format
    }

    override fun submitTimeUseDiary(
        connection: Connection,
        studyId: UUID,
        participantId: String,
        responses: List<TimeUseDiaryResponse>
    ): UUID {
        ParticipantCollectionGate(connection).requireActive(studyId, participantId)
        require(responses.size <= 1_000) { "Time use diary submission too large: ${responses.size} entries (max 1,000)" }
        val timeUseDiaryId = idGenerationService.getNextId()
        val submissionDate = OffsetDateTime.now()
        executeInsertTimeUseDiarySql(
            connection,
            timeUseDiaryId,
            studyId,
            participantId,
            responses,
            submissionDate
        )
        val diaryDay = tudDiaryDay(responses, submissionDate) {
            // Legacy forms with no dated activity need the study calendar. Reuse the form writer's transaction.
            connection.prepareStatement("SELECT settings FROM studies WHERE study_id = ?").use { statement ->
                statement.setObject(1, studyId)
                statement.executeQuery().use { rows ->
                    check(rows.next())
                    mapper.readValue<StudySettings>(rows.getString(1)).timeZone()
                }
            }
        }
        updateParticipantStats(studyId, participantId, submissionDate, diaryDay)
        logger.info(
            "submitted time use diary responses studyId={} participant={}",
            studyId,
            LogSanitizer.stableFingerprint(participantId, "participant")
        )
        return timeUseDiaryId
    }

    private fun updateParticipantStats(
        studyId: UUID,
        participantId: String,
        submissionDate: OffsetDateTime,
        diaryDay: LocalDate,
    ) {
        val currentStats = studyService.getParticipantStats(studyId, participantId)
        val uniqueDates: MutableSet<LocalDate> = (currentStats?.tudUniqueDates?.toMutableSet() ?: mutableSetOf())
        uniqueDates += diaryDay

        val participantStats = ParticipantStats(
            studyId = studyId,
            participantId = participantId,
            tudUniqueDates = uniqueDates,
            tudFirstDate = currentStats?.tudFirstDate ?: submissionDate,
            tudLastDate = submissionDate,
            androidFirstDate = currentStats?.androidFirstDate,
            androidLastDate = currentStats?.androidLastDate,
            androidUniqueDates = currentStats?.androidUniqueDates ?: setOf(),
            iosFirstDate = currentStats?.iosFirstDate,
            iosLastDate = currentStats?.iosLastDate,
            iosUniqueDates = currentStats?.iosUniqueDates ?: setOf()
        )
        studyService.insertOrUpdateParticipantStats(participantStats)
    }

    override fun getParticipantTUDSubmissionsByDate(
        studyId: UUID,
        participantId: String,
        startDate: OffsetDateTime,
        endDate: OffsetDateTime,
    ): Map<OffsetDateTime, Set<UUID>> {
        val submissionsByDate = mutableMapOf<OffsetDateTime, MutableSet<UUID>>()
        try {
            val hds = storageResolver.getPlatformReadStorage(PostgresFlavor.VANILLA)
            hds.connection.use { connection ->
                val result = executeGetSubmissionByDateSql(
                    connection,
                    studyId,
                    participantId,
                    startDate,
                    endDate
                )
                collectSubmissionsByDate(result, submissionsByDate)
            }
        } catch (ex: SQLException) {
            val failure = SqlFailures.sanitize(ex)
            logger.error(
                "Error fetching participant TUD submissions by date for studyId={}, participantRef={}",
                studyId,
                LogSanitizer.stableFingerprint(participantId, "participant"),
                failure
            )
            throw failure
        }
        return submissionsByDate
    }

    private fun collectSubmissionsByDate(
        result: ResultSet,
        submissionsByDate: MutableMap<OffsetDateTime, MutableSet<UUID>>,
    ) {
        while (result.next()) {
            val date = ResultSetAdapters.submissionDate(result)
            val id = ResultSetAdapters.submissionId(result)
            submissionsByDate.getOrPut(date) { mutableSetOf() }.add(id)
        }
    }

    override fun getStudyTUDSubmissionIdsByDate(
        studyId: UUID,
        startDate: OffsetDateTime,
        endDate: OffsetDateTime,
        timeZone: java.time.ZoneId,
    ): Map<LocalDate, Set<UUID>> {
        try {
            val hds = storageResolver.getPlatformReadStorage(PostgresFlavor.VANILLA)
            val submissions = BasePostgresIterable(
                PreparedStatementHolderSupplier(
                    hds,
                    getStudyTUDSubmissionsByDateSql
                ) { ps ->
                    var index = 1
                    ps.setObject(index++, studyId)
                    ps.setObject(index++, startDate)
                    ps.setObject(index, endDate)
                }
            ) {
                val date = ResultSetAdapters.submissionDate(it)
                val id = ResultSetAdapters.submissionId(it)
                Pair(tudSubmissionDay(date, timeZone), id)
            }.toList()

            val submissionsByDate: MutableMap<LocalDate, Set<UUID>> = mutableMapOf()
            submissions.forEach {
                submissionsByDate[it.first] = submissionsByDate.getOrDefault(it.first, setOf()) + setOf(it.second)
            }

            return submissionsByDate
        } catch (ex: SQLException) {
            val failure = SqlFailures.sanitize(ex)
            logger.error("Error fetching submission ids by date for studyId={}", studyId, failure)
            throw failure
        }
    }

    // reason: boundary catch — must log and rethrow any failure type from the DB read/JSON-decode path
    @Suppress("TooGenericExceptionCaught")
    override fun getStudyTUDSubmissions(
        studyId: UUID,
        participantIds: Set<String>?,
        downloadType: TimeUseDiaryDownloadDataType,
        startDate: OffsetDateTime,
        endDate: OffsetDateTime,
    ): Iterable<List<Map<String, Any>>> {
        if (downloadType == TimeUseDiaryDownloadDataType.Summarized) {
            return getTimeUseDiarySummarizedData(studyId, participantIds, startDate, endDate)
        }
        try {
            val hds = storageResolver.getPlatformReadStorage(PostgresFlavor.VANILLA)
            val studyZone by lazy {
                (studyService.getStudySettings(studyId)[StudySettingType.TimeUseDiary] as? TimeUseDiarySettings)
                    ?.timeZone?.let(ZoneId::of)
            }
            val postgresIterable = BasePostgresIterable(
                StreamingReadTransaction(
                    hds,
                    getTimeUseDiaryDayOrNightTimeDataSql(participantIds),
                    1024,
                    studyScope = storageResolver.studyReadScope(studyId),
                ) { ps -> bindSubmissionWindow(ps, studyId, startDate, endDate, participantIds) }) { rs ->
                when (downloadType) {
                    TimeUseDiaryDownloadDataType.DayTime -> getDayTimeDataColumnMapping(rs)
                    TimeUseDiaryDownloadDataType.NightTime -> getNightTimeDataColumnMapping(rs, studyZone)
                }
            }
            return TimeUseDiaryPostgresDownloadWrapper(postgresIterable).withColumnAdvice(downloadType.downloadColumnTitles.toList())
        } catch (ex: Exception) {
            logger.error("Error downloading TUD data for studyId={}", studyId, ex)
            throw ex
        }
    }

    // reason: boundary catch — must log and rethrow any failure type from the DB read/JSON-decode path
    @Suppress("TooGenericExceptionCaught")
    private fun getTimeUseDiarySummarizedData(
        studyId: UUID,
        participantIds: Set<String>?,
        startDate: OffsetDateTime,
        endDate: OffsetDateTime
    ): Iterable<List<Map<String, Any>>> {
        try {
            val hds = storageResolver.getPlatformReadStorage()
            val iterable = BasePostgresIterable(
                StreamingReadTransaction(
                    hds,
                    getSummarizedTimeUseDiarySql(participantIds),
                    1024,
                    studyScope = storageResolver.studyReadScope(studyId),
                ) { ps -> bindSubmissionWindow(ps, studyId, startDate, endDate, participantIds) }
            ) { getSummarizedDataColumnMapping(it) }

            return TimeUseDiaryPostgresDownloadWrapper(iterable)
                .withColumnAdvice(TimeUseDiaryDownloadDataType.Summarized.downloadColumnTitles.toList())
        } catch (ex: Exception) {
            logger.error("Error downloading summarized TUD data for studyId={}", studyId, ex)
            throw ex
        }
    }

    /* -------- Download Utils -------- */

    private fun bindSubmissionWindow(
        ps: PreparedStatement,
        studyId: UUID,
        startDate: OffsetDateTime,
        endDate: OffsetDateTime,
        participantIds: Set<String>?,
    ) {
        ps.setObject(1, studyId)
        ps.setObject(2, startDate)
        ps.setObject(3, endDate)
        participantIds?.let { ps.setArray(4, PostgresArrays.createTextArray(ps.connection, it)) }
    }

    private fun getDefaultColumnMapping(rs: ResultSet): Map<String, Any> {
        return mapOf(
            TimeUseDiaryColumnTitles.PARTICIPANT_ID to rs.getString(PARTICIPANT_ID.name),
            TimeUseDiaryColumnTitles.TIMESTAMP to rs.getObject(SUBMISSION_DATE.name, OffsetDateTime::class.java),
            TimeUseDiaryColumnTitles.STUDY_ID to rs.getObject(STUDY_ID.name),
            TimeUseDiaryColumnTitles.SUBMISSION_ID to rs.getObject(SUBMISSION_ID.name)
        )
    }

    private fun getSummarizedDataColumnMapping(rs: ResultSet): List<Map<String, Any>> {
        val defaultColumnMapping = getDefaultColumnMapping(rs)

        val values: List<TimeUseDiarySummarizedEntity> = mapper.readValue(rs.getString(SUMMARY_DATA.name))
        val valuesByVariableNames = values.associateBy { it.variable }

        val unmappedTitles = TimeUseDiaryDownloadDataType.Summarized.downloadColumnTitles - defaultColumnMapping.keys
        val summarizedValuesMapping = unmappedTitles.associateWith {
            valuesByVariableNames[it]?.value ?: ""
        }

        return listOf(defaultColumnMapping + summarizedValuesMapping)
    }

    private fun getDayTimeDataColumnMapping(rs: ResultSet): List<Map<String, Any>> {
        val result: MutableList<Map<String, Any>> = mutableListOf()

        val defaultColumnMapping = getDefaultColumnMapping(rs)

        val timeUseDiaryResponses: List<TimeUseDiaryResponse> = mapper.readValue(rs.getString(SUBMISSION.name))
        // A diary-level answer can carry an instant to disambiguate the repeated hour.
        val (diaryAnswers, activityAnswers) = timeUseDiaryResponses.partition { it.code in timeAnswers || it.startDateTime == null }
        val responsesByStartDateTime = activityAnswers
            .mapNotNull { response -> response.startDateTime?.let { it to response } }
            .groupBy({ it.first }, { it.second })
            .toSortedMap()
        val responsesWithoutStartDateTime = diaryAnswers.associateBy { it.code }

        var counter = 0
        responsesByStartDateTime.forEach { (startDateTime, responses) ->
            val endDateTime = responses.first().endDateTime

            val responsesByCode: Map<String, TimeUseDiaryResponse> = responses.associateBy { it.code }

            // An activity saved without an end time exports blank end and duration cells.
            val mappedColumns = mapOf(
                TimeUseDiaryColumnTitles.ACTIVITY_DURATION to
                    (endDateTime?.let { ChronoUnit.MINUTES.between(startDateTime, it) } ?: ""),
                TimeUseDiaryColumnTitles.ACTIVITY_COUNTER to ++counter,
                TimeUseDiaryColumnTitles.ACTIVITY_START_TIME to startDateTime.toLocalTime().format(formatter),
                TimeUseDiaryColumnTitles.ACTIVITY_END_TIME to (endDateTime?.toLocalTime()?.format(formatter) ?: ""),
            ) + defaultColumnMapping

            val additionalColumTitles = TimeUseDiaryDownloadDataType.DayTime.downloadColumnTitles - mappedColumns.keys
            val unmappedColumnTitles: MutableSet<String> = mutableSetOf()

            val timeRangeColumnMapping = additionalColumTitles.associateWith { title ->
                val questionCode = TimeUseDiaryColumnTitles.columnTitleToQuestionCodeMap[title] ?: return@associateWith "UNMAPPED"
                if (!responsesByCode.containsKey(questionCode)) {
                    unmappedColumnTitles.add(title)
                    setOf()
                } else {
                    responsesByCode.getValue(questionCode).response
                }
            }

            val nonTimeRangeColumnMapping = unmappedColumnTitles.associateWith { title ->
                val questionCode = TimeUseDiaryColumnTitles.columnTitleToQuestionCodeMap.getValue(title)
                responsesWithoutStartDateTime[questionCode]?.response ?: setOf()
            }

            result.add(mappedColumns + timeRangeColumnMapping + nonTimeRangeColumnMapping)
        }
        return result
    }

    // reason: TUD night-time mapping combines legacy and current answers with
    // interdependent time arithmetic; restructuring risks altering exported data
    @Suppress("LongMethod", "CyclomaticComplexMethod")
    private fun getNightTimeDataColumnMapping(rs: ResultSet, studyZone: ZoneId?): List<Map<String, Any>> {
        val defaultColumnMapping = getDefaultColumnMapping(rs)

        val responses: List<TimeUseDiaryResponse> = mapper.readValue(rs.getString(SUBMISSION.name))
        val responsesByCode = responses.associateBy { it.code }

        // The phone stores an offset for its primary activity, and just HH:mm for sleep.
        // Use the study's zone rules when consistent with that observation; preserve a traveler's own offset.
        val primary = responsesByCode[TimeUseDiaryQuestionCodes.PRIMARY_ACTIVITY]?.startDateTime
        val diaryZone = studyZone?.takeIf { primary == null || it.rules.getOffset(primary.toInstant()) == primary.offset }
            ?: primary?.offset ?: ZoneOffset.UTC

        val submission = rs.getObject(SUBMISSION_DATE.name, OffsetDateTime::class.java)
        val activityDate = tudDiaryDay(responses, submission) { diaryZone }

        val activityDayStartTime =
            responsesByCode.getValue(TimeUseDiaryQuestionCodes.DAY_START_TIME).response.first() //HH:MM format
        val activityDayEndTime = responsesByCode.getValue(TimeUseDiaryQuestionCodes.DAY_END_TIME).response.first()

        //Attempt to read out bed time and wake up time
        val bedTimeBeforeActivityDay =
            responsesByCode[TimeUseDiaryQuestionCodes.BED_TIME_BEFORE_ACTIVITY_DAY]?.response?.first()
        val wakeUpTimeAfterActivityDay =
            responsesByCode[TimeUseDiaryQuestionCodes.WAKE_UP_TIME_AFTER_ACTIVITY_DAY]?.response?.first()

        //This is the legacy wake up time and is only present in the original TUDs
        val todayWakeUpTime = responsesByCode[TimeUseDiaryQuestionCodes.TODAY_WAKEUP_TIME]?.response?.first()

        //Make sure we got a valid combination
        check(
            ((bedTimeBeforeActivityDay == null) && (wakeUpTimeAfterActivityDay == null) && (todayWakeUpTime != null))
                    || ((bedTimeBeforeActivityDay != null) xor (wakeUpTimeAfterActivityDay != null))
        ) {
            "Either bed time before activity day or wake up time after activity day must be provided, but not both"
        }

        // New clients persist the selected occurrence of a repeated wall time. Older answers carry only HH:mm.
        fun answerTime(day: LocalDate, rawTime: String, explicit: OffsetDateTime?): ZonedDateTime {
            val local = day.atTime(LocalTime.parse(rawTime))
            return explicit?.takeIf { it.toLocalDateTime() == local }?.toZonedDateTime() ?: local.atZone(diaryZone)
        }
        val activityDayStartDateTime = answerTime(activityDate, activityDayStartTime,
            responsesByCode[TimeUseDiaryQuestionCodes.DAY_START_TIME]?.startDateTime)
        val activityDayEndDateTime = answerTime(activityDate, activityDayEndTime,
            responsesByCode[TimeUseDiaryQuestionCodes.DAY_END_TIME]?.endDateTime)
        val bedTimeBeforeActivityDayDateTime = bedTimeBeforeActivityDay?.let {
            val explicit = responsesByCode[TimeUseDiaryQuestionCodes.BED_TIME_BEFORE_ACTIVITY_DAY]?.startDateTime
            val bedDay = if (explicit?.toLocalDate() == activityDate && explicit.isBefore(activityDayStartDateTime.toOffsetDateTime())) {
                activityDate
            } else {
                activityDate.minusDays(1)
            }
            answerTime(bedDay, it, explicit)
        }
        val wakeUpTimeAfterActivityDayDateTime = wakeUpTimeAfterActivityDay?.let {
            answerTime(activityDate.plusDays(1), it, responsesByCode[TimeUseDiaryQuestionCodes.WAKE_UP_TIME_AFTER_ACTIVITY_DAY]?.startDateTime)
        }
        val todayWakeUpDateTime = todayWakeUpTime?.let {
            answerTime(activityDate.plusDays(1), it, responsesByCode[TimeUseDiaryQuestionCodes.TODAY_WAKEUP_TIME]?.startDateTime)
        }

        val sleepHoursMapping = if (todayWakeUpDateTime != null) {
            mapOf(
                TimeUseDiaryColumnTitles.WAKE_UP_TODAY to (todayWakeUpDateTime.toLocalTime()?.format(formatter) ?: ""),
                TimeUseDiaryColumnTitles.SLEEP_HOURS to ChronoUnit.HOURS.between(
                    activityDayEndDateTime,
                    todayWakeUpDateTime
                ),
            )
        } else {
            if (bedTimeBeforeActivityDayDateTime != null) {
                mapOf(
                    TimeUseDiaryColumnTitles.BEDTIME_AFTER_ACTIVITY_DAY to (bedTimeBeforeActivityDayDateTime.toLocalTime()
                        ?.format(formatter) ?: ""),
                    TimeUseDiaryColumnTitles.SLEEP_HOURS to ChronoUnit.HOURS.between(
                        bedTimeBeforeActivityDayDateTime,
                        activityDayStartDateTime
                    )
                )
            } else if (wakeUpTimeAfterActivityDayDateTime != null) {
                mapOf(
                    TimeUseDiaryColumnTitles.WAKE_UP_TIME_AFTER_ACTIVITY_DAY to (wakeUpTimeAfterActivityDayDateTime.toLocalTime()
                        .format(formatter)),
                    TimeUseDiaryColumnTitles.SLEEP_HOURS to ChronoUnit.HOURS.between(
                        activityDayEndDateTime,
                        wakeUpTimeAfterActivityDayDateTime
                    )
                )
            } else {
                error("This should never happen due null checks above, but is needed to make compiler happy.")
            }
        }

        val timeRangeMapping = mapOf(
            TimeUseDiaryColumnTitles.WAKE_UP_YESTERDAY to activityDayStartDateTime.toLocalTime().format(formatter),
            TimeUseDiaryColumnTitles.BED_TIME_YESTERDAY to activityDayEndDateTime.toLocalTime().format(formatter),
            TimeUseDiaryColumnTitles.DAY_TIME_HOURS to ChronoUnit.HOURS.between(
                activityDayStartDateTime,
                activityDayEndDateTime
            ),
        ) + sleepHoursMapping

        val additionalColumTitles =
            TimeUseDiaryDownloadDataType.NightTime.downloadColumnTitles -
                defaultColumnMapping.keys -
                timeRangeMapping.keys -
                if (todayWakeUpTime == null) {
                    setOf(TimeUseDiaryColumnTitles.WAKE_UP_TODAY)
                } else {
                    setOf()
                }

        val additionalColumnMapping = additionalColumTitles.associateWith { title ->
            val code = TimeUseDiaryColumnTitles.columnTitleToQuestionCodeMap[title] ?: return@associateWith setOf("UNMAPPED")
            responsesByCode[code]?.response ?: setOf()
        }

        return listOf(defaultColumnMapping + additionalColumnMapping + timeRangeMapping)
    }

    /* -------- SQL helpers -------- */

    private fun executeInsertTimeUseDiarySql(
        connection: Connection,
        tudId: UUID,
        studyId: UUID,
        participantId: String,
        responses: List<TimeUseDiaryResponse>,
        submissionDate: OffsetDateTime
    ) {
        connection.prepareStatement(insertTimeUseDiarySql).use { ps ->
            var index = 1
            ps.setObject(index++, tudId)
            ps.setObject(index++, studyId)
            ps.setString(index++, participantId)
            ps.setObject(index++, submissionDate)
            ps.setString(index, mapper.writeValueAsString(responses))
            ps.executeUpdate()
        }
    }

    private fun executeGetSubmissionByDateSql(
        connection: Connection,
        studyId: UUID,
        participantId: String,
        startDate: OffsetDateTime,
        endDate: OffsetDateTime
    ): ResultSet {
        val preparedStatement = connection.prepareStatement(getSubmissionsByDateSql)
        var index = 1
        preparedStatement.setObject(index++, studyId)
        preparedStatement.setString(index++, participantId)
        preparedStatement.setObject(index++, startDate)
        preparedStatement.setObject(index, endDate)
        return preparedStatement.executeQuery()
    }

    private fun getTimeUseDiaryDayOrNightTimeDataSql(
        participantIds: Set<String>?
    ): String {
        var sql = """
             SELECT ${STUDY_ID.name}, ${SUBMISSION_ID.name}, ${PARTICIPANT_ID.name}, ${SUBMISSION_DATE.name}, ${SUBMISSION.name}
             FROM ${TIME_USE_DIARY_SUBMISSIONS.name}
             WHERE ${STUDY_ID.name} = ?
             AND ${SUBMISSION_DATE.name} >= ?
             AND ${SUBMISSION_DATE.name} < ?
        """.trimIndent()
        participantIds?.let {
            sql += " AND ${PARTICIPANT_ID.name} = ANY(?)"
        }
        // submission_id is the primary key, so two downloads of the same submissions list them in one order.
        return "$sql\nORDER BY ${SUBMISSION_DATE.name} ASC, ${SUBMISSION_ID.name} ASC"
    }

    private fun getSummarizedTimeUseDiarySql(
        participantIds: Set<String>?,
    ): String {
        var sql = """
            SELECT ${STUDY_ID.name}, ${SUBMISSION_ID.name}, ${PARTICIPANT_ID.name}, ${SUBMISSION_DATE.name}, ${SUMMARY_DATA.name}
            FROM ${TIME_USE_DIARY_SUMMARIZED.name}
            WHERE ${STUDY_ID.name} = ?
            AND ${SUBMISSION_DATE.name} >= ?
            AND ${SUBMISSION_DATE.name} < ?
        """.trimIndent()
        participantIds?.let {
            sql += " AND ${PARTICIPANT_ID.name} = ANY(?)"
        }
        // submission_id is the primary key, so two downloads of the same submissions list them in one order.
        return "$sql\nORDER BY ${SUBMISSION_DATE.name} ASC, ${SUBMISSION_ID.name} ASC"
    }

    /**
     * SQL String to create a [java.sql.PreparedStatement] to submit a study response for a participant
     *
     * @param tudId             Identifies the Time Use Diary submission
     * @param organizationId    Identifies the organization from which to insert submissions
     * @param studyId           Identifies the study from which to insert submissions
     * @param participantId     Identifies the participant for whom to insert submissions
     * @param responses         List of survey responses for a Time Use Diary study
     */
    private val insertTimeUseDiarySql = """
        INSERT INTO ${TIME_USE_DIARY_SUBMISSIONS.name}
        VALUES ( ?, ?, ?, ?, ?::jsonb )
    """.trimIndent()

    /**
     * SQL String to create a [java.sql.PreparedStatement] to retrieve study submissions for a participant within a date range
     *
     * @param studyId           Identifies the study from which to retrieve submissions
     * @param participantId     Identifies the participant for whom to retrieve submissions
     * @param startDate         Date that submissions must be submitted after or on
     * @param endDate           Exclusive end, as for downloads: a group must hold what its download returns
     */
    private val getSubmissionsByDateSql = """
        SELECT ${SUBMISSION_ID.name}, ${SUBMISSION_DATE.name}
        FROM ${TIME_USE_DIARY_SUBMISSIONS.name}
        WHERE ${STUDY_ID.name} = ?
        AND ${PARTICIPANT_ID.name} = ?
        AND ${SUBMISSION_DATE.name} >= ? AND ${SUBMISSION_DATE.name} < ?
        ORDER BY ${SUBMISSION_DATE.name} ASC, ${SUBMISSION_ID.name} ASC
    """.trimIndent()

    /**
     * SQL String to create a [java.sql.PreparedStatement] to retrieve all study submissions within a date range
     *
     * @param studyId           Identifies the study from which to retrieve submissions
     * @param startDate         Date that submissions must be submitted after or on
     * @param endDate           Exclusive end, as for downloads: a group must hold what its download returns
     */
    private val getStudyTUDSubmissionsByDateSql = """
        SELECT ${SUBMISSION_ID.name}, ${SUBMISSION_DATE.name}
        FROM ${TIME_USE_DIARY_SUBMISSIONS.name}
        WHERE ${STUDY_ID.name} = ?
        AND ${SUBMISSION_DATE.name} >= ? AND ${SUBMISSION_DATE.name} < ?
        ORDER BY ${SUBMISSION_DATE.name} ASC, ${SUBMISSION_ID.name} ASC
    """.trimIndent()

}
