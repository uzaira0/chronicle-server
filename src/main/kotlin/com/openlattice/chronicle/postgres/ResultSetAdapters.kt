/*
 * Copyright (C) 2017. OpenLattice, Inc
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 *
 * You can contact the owner of the copyright at support@openlattice.com
 *
 */
package com.openlattice.chronicle.postgres

import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.core.JsonToken
import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.geekbeast.mappers.mappers.ObjectMappers
import com.geekbeast.postgres.PostgresArrays
import com.geekbeast.rhizome.jobs.JobStatus
import com.openlattice.chronicle.authorization.AceKey
import com.openlattice.chronicle.authorization.AclKey
import com.openlattice.chronicle.authorization.Permission
import com.openlattice.chronicle.authorization.Principal
import com.openlattice.chronicle.authorization.PrincipalType
import com.openlattice.chronicle.authorization.Role
import com.openlattice.chronicle.authorization.SecurableObjectType
import com.openlattice.chronicle.authorization.SecurablePrincipal
import com.openlattice.chronicle.candidates.Candidate
import com.openlattice.chronicle.data.ParticipationStatus
import com.openlattice.chronicle.mapstores.ids.Range
import com.openlattice.chronicle.mapstores.stats.ParticipantKey
import com.openlattice.chronicle.notifications.DeliveryType
import com.openlattice.chronicle.notifications.NotificationType
import com.openlattice.chronicle.organizations.Organization
import com.openlattice.chronicle.participants.Participant
import com.openlattice.chronicle.participants.ParticipantStats
import com.openlattice.chronicle.services.jobs.ChronicleJob
import com.openlattice.chronicle.services.notifications.Notification
import com.openlattice.chronicle.services.upload.UsageEventColumn
import com.openlattice.chronicle.services.upload.UsageEventQueueEntry
import com.openlattice.chronicle.storage.ChroniclePostgresTables
import com.openlattice.chronicle.storage.ChroniclePostgresTables.Companion.ANDROID_DECODE_CHUNK_SIZE
import com.openlattice.chronicle.sources.SourceDeviceType
import com.openlattice.chronicle.storage.PostgresColumns.Companion.ACL_KEY
import com.openlattice.chronicle.storage.PostgresColumns.Companion.ACTIVE
import com.openlattice.chronicle.storage.PostgresColumns.Companion.ANDROID_FIRST_DATE
import com.openlattice.chronicle.storage.PostgresColumns.Companion.ANDROID_LAST_DATE
import com.openlattice.chronicle.storage.PostgresColumns.Companion.ANDROID_LAST_PING
import com.openlattice.chronicle.storage.PostgresColumns.Companion.ANDROID_UNIQUE_DATES
import com.openlattice.chronicle.storage.PostgresColumns.Companion.BODY
import com.openlattice.chronicle.storage.PostgresColumns.Companion.CANDIDATE_ID
import com.openlattice.chronicle.storage.PostgresColumns.Companion.CATEGORY
import com.openlattice.chronicle.storage.PostgresColumns.Companion.COMPLETED_AT
import com.openlattice.chronicle.storage.PostgresColumns.Companion.CONTACT
import com.openlattice.chronicle.storage.PostgresColumns.Companion.CREATED_AT
import com.openlattice.chronicle.storage.PostgresColumns.Companion.DATA_EXPIRES
import com.openlattice.chronicle.storage.PostgresColumns.Companion.DATA_RETENTION
import com.openlattice.chronicle.storage.PostgresColumns.Companion.DELETED_ROWS
import com.openlattice.chronicle.storage.PostgresColumns.Companion.DELIVERY_TYPE
import com.openlattice.chronicle.storage.PostgresColumns.Companion.DESCRIPTION
import com.openlattice.chronicle.storage.PostgresColumns.Companion.DESTINATION
import com.openlattice.chronicle.storage.PostgresColumns.Companion.DEVICE_TYPE
import com.openlattice.chronicle.storage.PostgresColumns.Companion.ENDED_AT
import com.openlattice.chronicle.storage.PostgresColumns.Companion.EXPIRATION_DATE
import com.openlattice.chronicle.storage.PostgresColumns.Companion.HTML
import com.openlattice.chronicle.storage.PostgresColumns.Companion.IOS_FIRST_DATE
import com.openlattice.chronicle.storage.PostgresColumns.Companion.IOS_LAST_DATE
import com.openlattice.chronicle.storage.PostgresColumns.Companion.IOS_LAST_PING
import com.openlattice.chronicle.storage.PostgresColumns.Companion.IOS_UNIQUE_DATES
import com.openlattice.chronicle.storage.PostgresColumns.Companion.JOB_DEFINITION
import com.openlattice.chronicle.storage.PostgresColumns.Companion.JOB_ID
import com.openlattice.chronicle.storage.PostgresColumns.Companion.LAT
import com.openlattice.chronicle.storage.PostgresColumns.Companion.LON
import com.openlattice.chronicle.storage.PostgresColumns.Companion.LSB
import com.openlattice.chronicle.storage.PostgresColumns.Companion.MESSAGE
import com.openlattice.chronicle.storage.PostgresColumns.Companion.MESSAGE_ID
import com.openlattice.chronicle.storage.PostgresColumns.Companion.MODULES
import com.openlattice.chronicle.storage.PostgresColumns.Companion.MSB
import com.openlattice.chronicle.storage.PostgresColumns.Companion.NAME
import com.openlattice.chronicle.storage.PostgresColumns.Companion.NOTIFICATION_ID
import com.openlattice.chronicle.storage.PostgresColumns.Companion.NOTIFICATION_TYPE
import com.openlattice.chronicle.storage.PostgresColumns.Companion.ORGANIZATION_ID
import com.openlattice.chronicle.storage.PostgresColumns.Companion.ORGANIZATION_IDS
import com.openlattice.chronicle.storage.PostgresColumns.Companion.PARTICIPANT_ID
import com.openlattice.chronicle.storage.PostgresColumns.Companion.PARTICIPANT_NOTES
import com.openlattice.chronicle.storage.PostgresColumns.Companion.PARTICIPANT_TAGS
import com.openlattice.chronicle.storage.PostgresColumns.Companion.PARTICIPATION_STATUS
import com.openlattice.chronicle.storage.PostgresColumns.Companion.PARTITION_INDEX
import com.openlattice.chronicle.storage.PostgresColumns.Companion.PERMISSIONS
import com.openlattice.chronicle.storage.PostgresColumns.Companion.PRINCIPAL_ID
import com.openlattice.chronicle.storage.PostgresColumns.Companion.PRINCIPAL_OF_ACL_KEY
import com.openlattice.chronicle.storage.PostgresColumns.Companion.PRINCIPAL_TYPE
import com.openlattice.chronicle.storage.PostgresColumns.Companion.QUESTIONNAIRE_ID
import com.openlattice.chronicle.storage.PostgresColumns.Companion.RANDOM_DEVICE_ID
import com.openlattice.chronicle.storage.PostgresColumns.Companion.QUESTIONS
import com.openlattice.chronicle.storage.PostgresColumns.Companion.RECURRENCE_RULE
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SECURABLE_OBJECT_ID
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SECURABLE_OBJECT_NAME
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SECURABLE_OBJECT_TYPE
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SECURABLE_PRINCIPAL_ID
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SETTINGS
import com.openlattice.chronicle.storage.PostgresColumns.Companion.STARTED_AT
import com.openlattice.chronicle.storage.PostgresColumns.Companion.STATUS
import com.openlattice.chronicle.storage.PostgresColumns.Companion.STORAGE
import com.openlattice.chronicle.storage.PostgresColumns.Companion.STUDY_DURATION
import com.openlattice.chronicle.storage.PostgresColumns.Companion.STUDY_ENDS
import com.openlattice.chronicle.storage.PostgresColumns.Companion.STUDY_GROUP
import com.openlattice.chronicle.storage.PostgresColumns.Companion.STUDY_ID
import com.openlattice.chronicle.storage.PostgresColumns.Companion.STUDY_PHONE_NUMBER
import com.openlattice.chronicle.storage.PostgresColumns.Companion.STUDY_VERSION
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SUBJECT
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SUBMISSION_DATE
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SUBMISSION_ID
import com.openlattice.chronicle.storage.PostgresColumns.Companion.TITLE
import com.openlattice.chronicle.storage.PostgresColumns.Companion.TUD_FIRST_DATE
import com.openlattice.chronicle.storage.PostgresColumns.Companion.TUD_LAST_DATE
import com.openlattice.chronicle.storage.PostgresColumns.Companion.TUD_UNIQUE_DATES
import com.openlattice.chronicle.storage.PostgresColumns.Companion.UPDATED_AT
import com.openlattice.chronicle.storage.PostgresColumns.Companion.UPLOADED_AT
import com.openlattice.chronicle.storage.PostgresColumns.Companion.UPLOAD_DATA
import com.openlattice.chronicle.storage.PostgresColumns.Companion.URL
import com.openlattice.chronicle.storage.PostgresEventColumns
import com.openlattice.chronicle.storage.PostgresEventColumns.Companion.APP_PACKAGE_NAME
import com.openlattice.chronicle.storage.PostgresEventColumns.Companion.ID
import com.openlattice.chronicle.storage.PostgresEventColumns.Companion.UPLOADED_AT
import com.openlattice.chronicle.storage.PostgresEventColumns.Companion.USERNAME
import com.openlattice.chronicle.storage.PostgresEventTables.Companion.UNIQUE_DATES
import com.openlattice.chronicle.study.Study
import com.openlattice.chronicle.study.StudyDuration
import com.openlattice.chronicle.study.StudyLimits
import com.openlattice.chronicle.survey.Questionnaire
import org.slf4j.LoggerFactory
import java.sql.Date
import java.sql.ResultSet
import java.sql.SQLException
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.*
import java.util.UUID

/**
 * Use for reading count field when performing an aggregation.
 */
public const val COUNT: String = "count"

/**
 * @author Matthew Tamayo-Rios &lt;matthew@openlattice.com&gt;
 */
public class ResultSetAdapters private constructor() {
    // reason: central ResultSet→domain mapper registry; splitting would churn pervasive call sites
    @Suppress("TooManyFunctions")
    internal companion object {
        private val logger = LoggerFactory.getLogger(ResultSetAdapters::class.java)
        private val mapper: ObjectMapper = ObjectMappers.newJsonMapper()

        @JvmStatic
        @Throws(SQLException::class)
        public fun range(rs: ResultSet): Range {
            val base: Long = rs.getLong(PARTITION_INDEX.name) shl 48
            val msb: Long = rs.getLong(MSB.name)
            val lsb: Long = rs.getLong(LSB.name)
            return Range(base, msb, lsb)
        }

        @Throws(SQLException::class)
        // reason: vararg AclKey constructor requires spread; UUID arrays are small
        @Suppress("SpreadOperator")
        public fun principalOfAclKey(rs: ResultSet): AclKey {
            val arr: Array<UUID> = try {
                checkNotNull(PostgresArrays.getUuidArray(rs, PRINCIPAL_OF_ACL_KEY.name)) {
                    "Principal of acl key cannot be null."
                }
            } catch (e: ClassCastException) {
                logger.error("Unable to read principal of acl key of acl key: {}", aclKey(rs))
                throw IllegalStateException("Unable to read principal of acl key", e)
            }
            return AclKey(*arr)
        }

        @Throws(SQLException::class)
        public fun securablePrincipal(rs: ResultSet): SecurablePrincipal {
            val principal: Principal = principal(rs)
            val aclKey = aclKey(rs)
            val title = title(rs)
            val description = description(rs)
            return when (principal.type) {
                PrincipalType.ROLE -> {
                    val id: UUID = aclKey[1]
                    val organizationId: UUID = aclKey[0]
                    Role(Optional.of(id), organizationId, principal, title, Optional.of(description))
                }

                else -> SecurablePrincipal(aclKey, principal, title, Optional.of(description))
            }
        }

        @Throws(SQLException::class)
        public fun permissions(rs: ResultSet): EnumSet<Permission> {
            val pStrArray: Array<String> = PostgresArrays.getTextArray(rs, PERMISSIONS.name)
            val permissions: EnumSet<Permission> = EnumSet.noneOf(Permission::class.java)
            pStrArray.forEach {
                try {
                    permissions.add(Permission.valueOf(it))
                } catch (e: IllegalArgumentException) {
                    logger.warn(
                        "Skipping unknown permission value '{}' found in database. " +
                            "Consider running a data migration to clean up legacy values.",
                        it,
                        e,
                    )
                }
            }
            return permissions
        }

        @Throws(SQLException::class)
        public fun id(rs: ResultSet): UUID {
            return UUID.fromString(rs.getString(ID.name))
        }

        @Throws(SQLException::class)
        public fun name(rs: ResultSet): String {
            return rs.getString(NAME.name)
        }

        @Throws(SQLException::class)
        public fun title(rs: ResultSet): String {
            return rs.getString(TITLE.name)
        }

        @Throws(SQLException::class)
        public fun description(rs: ResultSet): String {
            return rs.getString(DESCRIPTION.name)
        }

        @Throws(SQLException::class)
        public fun url(rs: ResultSet): String {
            return rs.getString(URL.name)
        }

        @Throws(SQLException::class)
        public fun principal(rs: ResultSet): Principal {
            val principalType: PrincipalType = PrincipalType.valueOf(rs.getString(PRINCIPAL_TYPE.name))
            val principalId: String = rs.getString(PRINCIPAL_ID.name)
            return Principal(principalType, principalId)
        }

        @Throws(SQLException::class)
        // reason: vararg AclKey constructor requires spread; UUID arrays are small
        @Suppress("SpreadOperator")
        public fun aclKey(rs: ResultSet): AclKey {
            return AclKey(*PostgresArrays.getUuidArray(rs, ACL_KEY.name)!!)
        }

        @Throws(SQLException::class)
        public fun aceKey(rs: ResultSet): AceKey {
            val aclKey = aclKey(rs)
            val principal: Principal = principal(rs)
            return AceKey(aclKey, principal)
        }

        @Throws(SQLException::class)
        public fun linkedHashSetUUID(rs: ResultSet, colName: String): LinkedHashSet<UUID> {
            @Suppress("UNCHECKED_CAST")
            return LinkedHashSet<UUID>((rs.getArray(colName).array as Array<UUID?>).filterNotNull())
        }

        @Throws(SQLException::class)
        public fun category(rs: ResultSet): SecurableObjectType {
            return SecurableObjectType.valueOf(rs.getString(CATEGORY.name))
        }

//        @Throws(SQLException::class)
//        fun contacts(rs: ResultSet): Set<String> {
//            return (rs.getArray(CONTACTS.getName()).getArray() as Array<String?>).filterNotNull().toSet()
//        }
//
//        @Throws(SQLException::class)
//        fun members(rs: ResultSet): java.util.LinkedHashSet<String> {
//            return Arrays.stream(rs.getArray(MEMBERS.getName()).getArray() as Array<String>)
//                    .collect(
//                            Collectors
//                                    .toCollection(
//                                            Supplier { LinkedHashSet() })
//                    )
//        }

        @Throws(SQLException::class)
        public fun securableObjectId(rs: ResultSet): UUID {
            return rs.getObject(SECURABLE_OBJECT_ID.name, UUID::class.java)
        }

        @Throws(SQLException::class)
        public fun securableObjectName(rs: ResultSet): String {
            return rs.getString(SECURABLE_OBJECT_NAME.name)
        }

        @Throws(SQLException::class)
        public fun organizationId(rs: ResultSet): UUID {
            return rs.getObject(ORGANIZATION_ID.name, UUID::class.java)
        }

        @Throws(SQLException::class)
        public fun securableObjectType(rs: ResultSet): SecurableObjectType {
            return SecurableObjectType.valueOf(rs.getString(SECURABLE_OBJECT_TYPE.name))
        }

//        @Throws(SQLException::class, IOException::class)
//        fun roles(rs: ResultSet): Map<UUID, AclKey> {
//            return mapper.readValue(rs.getString(PostgresColumn.ROLES.getName()), rolesTypeRef)
//        }

        @Throws(SQLException::class)
        public fun count(rs: ResultSet): Long {
            return rs.getLong(COUNT)
        }

        @Throws(SQLException::class)
        public fun expirationDate(rs: ResultSet): OffsetDateTime {
            return rs.getObject(EXPIRATION_DATE.name, OffsetDateTime::class.java)
        }

        @Throws(SQLException::class)
        public fun exists(rs: ResultSet): Boolean {
            return rs.getBoolean("exists")
        }

        @Throws(SQLException::class)
        public fun username(rs: ResultSet): String {
            return rs.getString(USERNAME.name)
        }


        @Throws(SQLException::class)
        public fun studyId(rs: ResultSet): UUID = rs.getObject(STUDY_ID.name, UUID::class.java)


        @Throws(SQLException::class)
        public fun studyLimits(rs: ResultSet): StudyLimits {
            return StudyLimits(
                rs.getString(STUDY_DURATION.name)?.let { mapper.readValue<StudyDuration>(it) },
                mapper.readValue(rs.getString(DATA_RETENTION.name)),
                rs.getObject(STUDY_ENDS.name, OffsetDateTime::class.java),
                rs.getObject(DATA_EXPIRES.name, OffsetDateTime::class.java),
            )
        }

        @Throws(SQLException::class)
        public fun study(rs: ResultSet): Study {
            return Study(
                rs.getObject(STUDY_ID.name, UUID::class.java),
                rs.getString(TITLE.name),
                rs.getString(DESCRIPTION.name) ?: "",
                rs.getObject(CREATED_AT.name, OffsetDateTime::class.java),
                rs.getObject(UPDATED_AT.name, OffsetDateTime::class.java),
                rs.getObject(STARTED_AT.name, OffsetDateTime::class.java),
                rs.getObject(ENDED_AT.name, OffsetDateTime::class.java),
                rs.getDouble(LAT.name),
                rs.getDouble(LON.name),
                rs.getString(STUDY_GROUP.name) ?: "",
                rs.getString(STUDY_VERSION.name) ?: "",
                rs.getString(CONTACT.name) ?: "",
                PostgresArrays.getUuidArray(rs, ORGANIZATION_IDS.name)?.toSet() ?: setOf(),
                rs.getString(STORAGE.name),
                mapper.readValue(rs.getString(SETTINGS.name)),
                mapper.readValue(rs.getString(MODULES.name)),
                rs.getString(STUDY_PHONE_NUMBER.name) ?: "",
                settingsRevision = rs.getLong("settings_revision"),
            )
        }

        @Throws(SQLException::class)
        public fun organization(rs: ResultSet): Organization {
            return Organization(
                rs.getObject(ORGANIZATION_ID.name, UUID::class.java),
                rs.getString(TITLE.name),
                rs.getString(DESCRIPTION.name),
            )
        }

        @Throws(SQLException::class)
        public fun candidate(rs: ResultSet): Candidate {
            return Candidate(
                rs.getObject(CANDIDATE_ID.name, UUID::class.java),
            )
        }

        @Throws(SQLException::class)
        public fun participantStatus(rs: ResultSet): ParticipationStatus {
            return ParticipationStatus.valueOf(rs.getString(PARTICIPATION_STATUS.name))
        }

        @Throws(SQLException::class)
        public fun candidateId(rs: ResultSet): UUID {
            return rs.getObject(CANDIDATE_ID.name, UUID::class.java)
        }

        @Throws(SQLException::class)
        public fun storage(rs: ResultSet): String {
            return rs.getString(STORAGE.name)
        }

        @Throws(SQLException::class)
        public fun chronicleJob(rs: ResultSet): ChronicleJob {
            return ChronicleJob(
                rs.getObject(JOB_ID.name, UUID::class.java),
                rs.getObject(SECURABLE_PRINCIPAL_ID.name, UUID::class.java),
                Principal(PrincipalType.valueOf(rs.getString(PRINCIPAL_TYPE.name)), rs.getString(PRINCIPAL_ID.name)),
                rs.getObject(CREATED_AT.name, OffsetDateTime::class.java),
                rs.getObject(UPDATED_AT.name, OffsetDateTime::class.java),
                rs.getObject(COMPLETED_AT.name, OffsetDateTime::class.java),
                JobStatus.valueOf(rs.getString(STATUS.name)),
                rs.getString(CONTACT.name),
                definition = mapper.readValue(rs.getString(JOB_DEFINITION.name)),
                rs.getString(MESSAGE.name),
                rs.getLong(DELETED_ROWS.name)
            )
        }

        @Throws(SQLException::class)
        public fun participant(rs: ResultSet): Participant {
            val tags = (rs.getArray(PARTICIPANT_TAGS.name)?.array as? Array<*>)
                ?.map { it as String }?.toSet() ?: emptySet()
            return Participant(
                rs.getString(PARTICIPANT_ID.name),
                Candidate(id = rs.getObject(CANDIDATE_ID.name, UUID::class.java)),
                participantStatus(rs),
                rs.getString(PARTICIPANT_NOTES.name),
                tags,
                rs.getObject("withdrawn_at", OffsetDateTime::class.java),
                rs.getObject("processing_blocked_at", OffsetDateTime::class.java),
                rs.getString("processing_block_reason"),
                rs.getString("processing_blocked_by"),
                rs.getLong("status_revision"),
            )
        }

        @Throws(SQLException::class)
        public fun notification(rs: ResultSet): Notification {
            return Notification(
                rs.getObject(NOTIFICATION_ID.name, UUID::class.java),
                rs.getObject(STUDY_ID.name, UUID::class.java),
                rs.getString(PARTICIPANT_ID.name),
                rs.getObject(CREATED_AT.name, OffsetDateTime::class.java),
                rs.getObject(UPDATED_AT.name, OffsetDateTime::class.java),
                rs.getString(STATUS.name),
                rs.getString(MESSAGE_ID.name),
                NotificationType.valueOf(rs.getString(NOTIFICATION_TYPE.name)),
                DeliveryType.valueOf(rs.getString(DELIVERY_TYPE.name)),
                rs.getString(SUBJECT.name),
                rs.getString(BODY.name),
                rs.getString(DESTINATION.name),
                rs.getBoolean(HTML.name)
            )
        }

        @Throws(SQLException::class)
        public fun questionnaire(rs: ResultSet): Questionnaire {
            return Questionnaire(
                rs.getObject(QUESTIONNAIRE_ID.name, UUID::class.java),
                rs.getString(TITLE.name),
                rs.getObject(CREATED_AT.name, OffsetDateTime::class.java),
                rs.getString(DESCRIPTION.name),
                rs.getBoolean(ACTIVE.name),
                mapper.readValue(rs.getString(QUESTIONS.name)),
                rs.getString(RECURRENCE_RULE.name)
            )
        }

        @Throws(SQLException::class)
        public fun participantStats(rs: ResultSet): ParticipantStats {
            @Suppress("UNCHECKED_CAST")
            val androidDates: Array<Date> = rs.getArray(ANDROID_UNIQUE_DATES.name).array as Array<Date>
            @Suppress("UNCHECKED_CAST")
            val tudDates: Array<Date> = rs.getArray(TUD_UNIQUE_DATES.name).array as Array<Date>
            @Suppress("UNCHECKED_CAST")
            val iosDates: Array<Date> = rs.getArray(IOS_UNIQUE_DATES.name).array as Array<Date>

            return ParticipantStats(
                rs.getObject(STUDY_ID.name, UUID::class.java),
                rs.getString(PARTICIPANT_ID.name),
                rs.getObject(ANDROID_LAST_PING.name, OffsetDateTime::class.java),
                rs.getObject(ANDROID_FIRST_DATE.name, OffsetDateTime::class.java),
                rs.getObject(ANDROID_LAST_DATE.name, OffsetDateTime::class.java),
                androidDates.map { it.toLocalDate() }.toSet(),
                rs.getObject(IOS_LAST_PING.name, OffsetDateTime::class.java),
                rs.getObject(IOS_FIRST_DATE.name, OffsetDateTime::class.java),
                rs.getObject(IOS_LAST_DATE.name, OffsetDateTime::class.java),
                iosDates.map { it.toLocalDate() }.toSet(),
                rs.getObject(TUD_FIRST_DATE.name, OffsetDateTime::class.java),
                rs.getObject(TUD_LAST_DATE.name, OffsetDateTime::class.java),
                tudDates.map { it.toLocalDate() }.toSet()
            )
        }

        @Throws(SQLException::class)
        public fun systemApp(rs: ResultSet): String {
            return rs.getString(APP_PACKAGE_NAME.name)
        }

        @Throws(SQLException::class)
        public fun submissionDate(rs: ResultSet): OffsetDateTime {
            return rs.getObject(SUBMISSION_DATE.name, OffsetDateTime::class.java)
        }

        @Throws(SQLException::class)
        public fun submissionId(rs: ResultSet): UUID {
            return UUID.fromString(rs.getString(SUBMISSION_ID.name))
        }

        internal fun forEachUsageEventChunk(rs: ResultSet, consume: (List<UsageEventQueueEntry>) -> Unit) {
            check(rs.getLong(ChroniclePostgresTables.CLAIM_PAYLOAD_BYTES) <= ChroniclePostgresTables.MAX_ANDROID_CLAIM_BYTES) {
                "Buffered usage row exceeds the claim byte limit; drain rolled back without loading its payload"
            }
            val studyId = rs.getObject(STUDY_ID.name, UUID::class.java)
            val participantId = rs.getString(PARTICIPANT_ID.name)
            val uploadedAt = rs.getObject(PostgresEventColumns.UPLOADED_AT.name, OffsetDateTime::class.java)
            val randomDeviceId = rs.getObject(RANDOM_DEVICE_ID.name, UUID::class.java)
            rs.getCharacterStream(UPLOAD_DATA.name).use { stream ->
                mapper.factory.createParser(stream).use { parser ->
                    consumeUsageEventChunks(parser, consume) { columns ->
                        UsageEventQueueEntry(studyId, participantId, columns, uploadedAt, randomDeviceId)
                    }
                }
            }
        }

        private fun consumeUsageEventChunks(
            parser: JsonParser,
            consume: (List<UsageEventQueueEntry>) -> Unit,
            entryFor: (Map<String, UsageEventColumn>) -> UsageEventQueueEntry,
        ) {
            check(parser.nextToken() == JsonToken.START_ARRAY) { "Buffered usage data must be an array" }
            parser.nextToken()
            mapper.readerFor(object : TypeReference<Map<String, UsageEventColumn>>() {})
                .readValues<Map<String, UsageEventColumn>>(parser).use { events ->
                    while (events.hasNextValue()) {
                        val chunk = ArrayList<UsageEventQueueEntry>(ANDROID_DECODE_CHUNK_SIZE)
                        while (chunk.size < ANDROID_DECODE_CHUNK_SIZE && events.hasNextValue()) {
                            chunk.add(entryFor(events.nextValue()))
                        }
                        consume(chunk)
                    }
                }
        }

        @Throws(SQLException::class)
        public fun participantKey(rs: ResultSet): ParticipantKey {
            return ParticipantKey(studyId(rs), rs.getString(PARTICIPANT_ID.name))
        }

        @Throws(SQLException::class)
        public fun uniqueDates(rs: ResultSet): Set<LocalDate> {
            return rs
                .getString(UNIQUE_DATES)
                .split(",")
                .mapTo(mutableSetOf<LocalDate>()) { LocalDate.parse(it) }
        }

        @Throws(SQLException::class)
        public fun deviceType(rs: ResultSet): SourceDeviceType {
            return SourceDeviceType.valueOf(rs.getString(DEVICE_TYPE.name))
        }

        public fun deviceTypes(rs: ResultSet): Set<SourceDeviceType> {
            return PostgresArrays
                .getTextArray(rs, DEVICE_TYPE.name)
                .mapTo(EnumSet.noneOf(SourceDeviceType::class.java)) { SourceDeviceType.valueOf(it) }
        }
    }
}
