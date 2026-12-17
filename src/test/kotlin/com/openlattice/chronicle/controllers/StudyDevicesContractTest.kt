package com.openlattice.chronicle.controllers

import com.openlattice.chronicle.ChronicleServerTests
import com.openlattice.chronicle.services.enrollment.EnrollmentService
import com.openlattice.chronicle.storage.rls.RLSRequestContext
import com.openlattice.chronicle.study.Study
import com.openlattice.chronicle.util.tests.TestDataFactory
import org.junit.Test

class StudyDevicesContractTest : ChronicleServerTests() {
    @Test fun deviceMetadataIsAnObjectAndOnlyAppInstancesAreReported() {
        val study = clientUser1.studyApi.createStudy(Study(title = "device contract", contact = "test@example.org"))
        val participant = TestDataFactory.participant().copy(participantId = StudyDeviceGolden.PARTICIPANT)
        clientUser1.studyApi.registerParticipant(study, participant)
        RLSRequestContext.withSystemContext {
            StudyDeviceGolden.register(testServer.context.getBean(EnrollmentService::class.java), study)
        }
        StudyDeviceGolden.assertMatches(clientUser1.studyApi.getStudyDevices(study))
    }
}
