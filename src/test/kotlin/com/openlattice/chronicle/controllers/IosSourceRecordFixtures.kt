package com.openlattice.chronicle.controllers

import com.openlattice.chronicle.collection.IosBatteryEvent
import com.openlattice.chronicle.collection.IosBatteryState
import com.openlattice.chronicle.collection.IosCollectionSource
import com.openlattice.chronicle.collection.IosMotionActivitySample
import com.openlattice.chronicle.collection.IosMotionConfidence
import com.openlattice.chronicle.collection.IosNetworkInterface
import com.openlattice.chronicle.collection.IosNetworkPathEvent
import com.openlattice.chronicle.collection.IosNetworkPathStatus
import com.openlattice.chronicle.collection.IosObservation
import com.openlattice.chronicle.collection.IosPedometerBin
import com.openlattice.chronicle.collection.IosScreenState
import com.openlattice.chronicle.collection.IosScreenStateEvent
import com.openlattice.chronicle.collection.IosScreenStateKind
import com.openlattice.chronicle.collection.IosSoundClassificationWindow
import com.openlattice.chronicle.collection.IosSoundLabel
import com.openlattice.chronicle.collection.IosSourceRecord
import com.openlattice.chronicle.collection.IosUserIdentificationAnswer
import com.openlattice.chronicle.collection.IosUserIdentificationPrompt
import com.openlattice.chronicle.collection.IosUserIdentificationTrigger
import java.time.OffsetDateTime
import java.util.UUID

/** One plausible record of each iOS source that has a table of its own, captured at a given device time. */
internal object IosSourceRecordFixtures {
    private const val ZONE = "America/Santiago"
    private const val PRODUCER = "2026.12.03 (12)"

    /** Every record's first observed instant is [captured], so an erasure cutoff judges each the same way. */
    fun record(source: IosCollectionSource, captured: OffsetDateTime, id: UUID = UUID.randomUUID()): IosSourceRecord =
        when (source) {
            IosCollectionSource.SCREEN_STATE -> IosScreenStateEvent(id, captured, ZONE, PRODUCER, IosScreenStateKind.display,
                IosScreenState.on, IosObservation.notification)
            IosCollectionSource.MOTION_ACTIVITY -> IosMotionActivitySample(id, captured.plusMinutes(5), ZONE, PRODUCER, captured,
                IosMotionConfidence.high, stationary = false, walking = true, running = false, automotive = false,
                cycling = false, unknown = false)
            IosCollectionSource.PEDOMETER -> IosPedometerBin(id, captured.plusMinutes(15), ZONE, PRODUCER, captured,
                captured.plusMinutes(15), steps = 812, distanceMeters = 601.5, floorsAscended = 1, floorsDescended = 0,
                averageActivePace = 0.8)
            IosCollectionSource.BATTERY -> IosBatteryEvent(id, captured, ZONE, PRODUCER, level = 0.64,
                state = IosBatteryState.unplugged, lowPowerMode = false, observedBy = IosObservation.launch_snapshot)
            IosCollectionSource.NETWORK_PATH -> IosNetworkPathEvent(id, captured, ZONE, PRODUCER, IosNetworkPathStatus.satisfied,
                setOf(IosNetworkInterface.wifi), isExpensive = false, isConstrained = false)
            IosCollectionSource.SOUND_CLASSIFICATION -> IosSoundClassificationWindow(id, captured.plusSeconds(3), ZONE, PRODUCER,
                captured, 3, listOf(IosSoundLabel("speech", 0.91), IosSoundLabel("music", 0.12)))
            IosCollectionSource.USER_IDENTIFICATION -> IosUserIdentificationPrompt(id, captured.plusSeconds(20), ZONE, PRODUCER,
                captured, captured.plusSeconds(20), IosUserIdentificationAnswer.participant,
                IosUserIdentificationTrigger.device_activity_threshold, 30)
            else -> throw IllegalArgumentException("${source.id} has no table of its own")
        }
}
