package com.openlattice.chronicle.storage

import com.openlattice.chronicle.study.StudyTeamNote
import com.openlattice.chronicle.study.StudyTeamNoteRequest
import java.sql.Connection
import java.sql.ResultSet
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/**
 * The study team's dated notes about a participant (`study_team_notes`, V9_9_1__separated_types.sql), in the caller's
 * connection. Each call names the study and the participant, so a note id from another study or participant matches
 * nothing. The table's row security limits every statement to the caller's studies.
 */
internal class StudyTeamNotesRepository(private val connection: Connection) {

    fun participantExists(studyId: UUID, participantId: String): Boolean =
        connection.prepareStatement(PARTICIPANT_SQL).use { ps ->
            ps.setObject(1, studyId)
            ps.setString(2, participantId)
            ps.executeQuery().use { it.next() }
        }

    fun list(studyId: UUID, participantId: String): List<StudyTeamNote> =
        connection.prepareStatement(LIST_SQL).use { ps ->
            ps.setObject(1, studyId)
            ps.setString(2, participantId)
            ps.executeQuery().use { rows -> buildList { while (rows.next()) add(note(rows)) } }
        }

    fun create(studyId: UUID, participantId: String, request: StudyTeamNoteRequest, author: String): StudyTeamNote =
        connection.prepareStatement(INSERT_SQL).use { ps ->
            ps.setObject(1, studyId)
            ps.setString(2, participantId)
            ps.setObject(3, request.refersTo)
            ps.setString(4, request.note)
            ps.setString(5, author)
            ps.executeQuery().use { rows -> check(rows.next()) { "INSERT RETURNING produced no row" }; note(rows) }
        }

    /** The edited note, or null when the study and participant hold no note with [noteId]. */
    fun update(studyId: UUID, participantId: String, noteId: UUID, request: StudyTeamNoteRequest, editor: String): StudyTeamNote? =
        connection.prepareStatement(UPDATE_SQL).use { ps ->
            ps.setObject(1, request.refersTo)
            ps.setString(2, request.note)
            ps.setString(3, editor)
            ps.setObject(4, noteId)
            ps.setObject(5, studyId)
            ps.setString(6, participantId)
            ps.executeQuery().use { rows -> if (rows.next()) note(rows) else null }
        }

    fun delete(studyId: UUID, participantId: String, noteId: UUID): Boolean =
        connection.prepareStatement(DELETE_SQL).use { ps ->
            ps.setObject(1, noteId)
            ps.setObject(2, studyId)
            ps.setString(3, participantId)
            ps.executeUpdate() == 1
        }

    private fun note(rows: ResultSet) = StudyTeamNote(
        noteId = rows.getObject("note_id", UUID::class.java),
        participantId = rows.getString("participant_id"),
        refersTo = rows.getObject("refers_to", LocalDate::class.java),
        note = rows.getString("note"),
        writtenBy = rows.getString("written_by"),
        writtenAt = rows.getObject("written_at", OffsetDateTime::class.java),
        editedBy = rows.getString("edited_by"),
        editedAt = rows.getObject("edited_at", OffsetDateTime::class.java),
    )

    private companion object {
        const val COLUMNS = "note_id, participant_id, refers_to, note, written_by, written_at, edited_by, edited_at"
        const val PARTICIPANT_SQL = "SELECT 1 FROM study_participants WHERE study_id = ? AND participant_id = ?"
        const val LIST_SQL = "SELECT $COLUMNS FROM study_team_notes WHERE study_id = ? AND participant_id = ? " +
            "ORDER BY refers_to, written_at, note_id"
        const val INSERT_SQL = "INSERT INTO study_team_notes (study_id, participant_id, refers_to, note, written_by) " +
            "VALUES (?, ?, ?, ?, ?) RETURNING $COLUMNS"
        const val UPDATE_SQL = "UPDATE study_team_notes SET refers_to = ?, note = ?, edited_by = ?, edited_at = now() " +
            "WHERE note_id = ? AND study_id = ? AND participant_id = ? RETURNING $COLUMNS"
        const val DELETE_SQL = "DELETE FROM study_team_notes WHERE note_id = ? AND study_id = ? AND participant_id = ?"
    }
}
