package com.openlattice.chronicle.services.studies

import com.openlattice.chronicle.data.ParticipationStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException

class ParticipationStatusUpdateTest {
    private val editable = listOf(
        ParticipationStatus.ENROLLED,
        ParticipationStatus.NOT_ENROLLED,
        ParticipationStatus.PAUSED,
        ParticipationStatus.COLLECTION_COMPLETED,
    )

    @Test
    fun everyEditablePairPreservesChangesAndIdempotentRetries() {
        for (from in editable) {
            for (to in editable) {
                assertEquals(from != to, shouldUpdateParticipationStatus(from.name, 4, to, 4) { false })
                assertRejected(HttpStatus.PRECONDITION_FAILED, from.name, to, expectedRevision = 3)
            }
        }
    }

    @Test
    fun unknownAndDeviceOnlyTargetsAreInvalidEvenOnIdenticalReplay() {
        for (to in listOf(ParticipationStatus.UNKNOWN, ParticipationStatus.ERASED)) {
            for (from in ParticipationStatus.entries) {
                assertRejected(HttpStatus.BAD_REQUEST, from.name, to)
                assertRejected(HttpStatus.BAD_REQUEST, from.name, to, expectedRevision = 3)
            }
        }
    }

    @Test
    fun unknownOrFutureStoredStateCannotBeOverwrittenEvenWithItsRevision() {
        for (from in listOf("UNKNOWN", "ERASED", "FUTURE_STATUS", "enrolled", "")) {
            for (to in editable) {
                assertRejected(HttpStatus.CONFLICT, from, to)
                assertRejected(HttpStatus.PRECONDITION_FAILED, from, to, expectedRevision = 3)
            }
        }
    }

    @Test
    fun phoneWithdrawalRejectsEveryChangeAndStillAllowsTheStopReceiptToBeRetried() {
        for (to in editable) {
            if (to == ParticipationStatus.NOT_ENROLLED) {
                assertEquals(false, shouldUpdateParticipationStatus("NOT_ENROLLED", 5, to, 5) { true })
            } else {
                val error = assertThrows(ParticipantWithdrawnException::class.java) {
                    shouldUpdateParticipationStatus("NOT_ENROLLED", 5, to, 5) { true }
                }
                assertEquals(HttpStatus.CONFLICT, error.statusCode)
                assertEquals("PARTICIPANT_WITHDRAWN", error.code)
            }
        }
    }

    private fun assertRejected(status: HttpStatus, from: String, to: ParticipationStatus, expectedRevision: Long = 4) {
        val error = assertThrows(ResponseStatusException::class.java) {
            shouldUpdateParticipationStatus(from, 4, to, expectedRevision) { error("invalid or stale") }
        }
        assertEquals("$from -> $to", status, error.statusCode)
    }
}
