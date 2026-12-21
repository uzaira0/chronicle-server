package com.openlattice.chronicle.services.enrollment

import com.openlattice.chronicle.data.MobileParticipationStatus
import com.openlattice.chronicle.data.ParticipationStatus
import com.openlattice.chronicle.participants.Participant
import com.openlattice.chronicle.sources.SourceDevice
import java.sql.Connection
import java.util.*

/**
 *
 * @author Matthew Tamayo-Rios &lt;matthew@openlattice.com&gt;
 */
/**
 * @author alfoncenzioka &lt;alfonce@openlattice.com&gt;
 */
public interface EnrollmentManager : DeviceEnrollmentStatus {
    public fun registerDevice(
        studyId: UUID,
        participantId: String,
        randomDeviceId: UUID,
        sourceDevice: SourceDevice
    ): UUID

    public fun isKnownDatasource(studyId: UUID, participantId: String, randomDeviceId: UUID): Boolean
    public fun isKnownParticipant(studyId: UUID, participantId: String): Boolean

    public fun getParticipant(studyId: UUID, participantId: String): Participant
    public fun getParticipationStatus(studyId: UUID, participantId: String): ParticipationStatus

    public fun getStudyParticipants(studyId: UUID): Set<Participant>
    public fun studyExists(studyId: UUID): Boolean
    public fun getOrganizationIdForStudy(studyId: UUID): UUID

    public fun registerParticipant(
        connection: Connection,
        studyId: UUID,
        participantId: String,
        candidateId: UUID,
        participationStatus: ParticipationStatus
    )
}

public interface DeviceEnrollmentStatus {
    /**
     * Status for a caller that already proved a device key bound to this study and participant.
     * An erasure quarantine or completed erasure reads as ERASED. HTTP callers adapt that to
     * NOT_ENROLLED for installed clients without the erasure-status capability.
     */
    public fun getDeviceParticipationStatus(studyId: UUID, participantId: String): ParticipationStatus

    /** [getDeviceParticipationStatus] for the phone's status poll: also the capture windows and the server's clock. */
    public fun getDeviceCollectionStatus(studyId: UUID, participantId: String, keyId: UUID): MobileParticipationStatus
}
