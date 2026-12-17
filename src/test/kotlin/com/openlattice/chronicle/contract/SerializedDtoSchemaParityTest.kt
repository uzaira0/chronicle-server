package com.openlattice.chronicle.contract

import com.fasterxml.jackson.annotation.JsonInclude
import com.openlattice.chronicle.android.AndroidSensorSetting
import com.openlattice.chronicle.collection.AndroidSourceSetting
import com.openlattice.chronicle.collection.CollectionCadence
import com.openlattice.chronicle.collection.HealthConnectRecordType
import com.openlattice.chronicle.collection.InteractionPolicy
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.openlattice.chronicle.android.AndroidDeviceSensorAvailability
import com.openlattice.chronicle.android.AndroidSensorSample
import com.openlattice.chronicle.android.AndroidSensorType
import com.openlattice.chronicle.android.StudySensorAvailability
import com.openlattice.chronicle.collection.CollectionAcknowledgmentEntry
import com.openlattice.chronicle.participants.ParticipantStats
import com.openlattice.chronicle.study.StudyUpdate
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.reflect.full.primaryConstructor

class SerializedDtoSchemaParityTest {
    @Test
    fun sevenSchemasMatchSerializedPropertiesRequiredFieldsAndNullability() {
        val mapper = jacksonObjectMapper().registerModule(JavaTimeModule())
        val schemas = ObjectMapper(YAMLFactory()).readTree(File("../chronicle-api/chronicle.yaml"))["components"]["schemas"]
        val study = UUID.randomUUID()
        val samples = listOf(
            ParticipantStats(study, "P-1"), AndroidDeviceSensorAvailability(),
            StudySensorAvailability("P-1", "phone", AndroidDeviceSensorAvailability()),
            AndroidSensorSample(UUID.randomUUID(), AndroidSensorType.values().first(), OffsetDateTime.now(), "UTC"),
            StudyUpdate(),
            // Every option set, so each documented property is serialized (an absent option is left out, not null).
            AndroidSourceSetting(true, collectionCadence = CollectionCadence(intervalSeconds = 900),
                sensorPolicy = AndroidSensorSetting(setOf(AndroidSensorType.accelerometer)), interactionPolicy = InteractionPolicy(),
                healthConnectRecordTypes = setOf(HealthConnectRecordType.STEPS)),
            CollectionAcknowledgmentEntry(studyId = study, participantId = "P-1", sourceRandomDeviceId = "phone",
                platform = com.openlattice.chronicle.collection.CollectionPlatform.android, build = "research", acknowledgedSources = emptySet(),
                acknowledgedAt = OffsetDateTime.now()),
        )
        for (sample in samples) {
            val name = sample.javaClass.simpleName
            val json = mapper.valueToTree<JsonNode>(sample)
            val schema = schemas[name]
            assertEquals("$name serialized properties", json.fieldNames().asSequence().toSet(), schema["properties"].fieldNames().asSequence().toSet(
                ))
            val required = sample::class.primaryConstructor!!.parameters.filter { !it.isOptional }.mapNotNull { it.name }.toSet()
            assertEquals("$name required input", required, schema.path("required").map { it.asText() }.toSet())
            // A class that leaves out null values never writes null: its optional fields are absent, not nullable.
            val writesNulls = sample.javaClass.getAnnotation(JsonInclude::class.java)?.value != JsonInclude.Include.NON_NULL
            for (parameter in sample::class.primaryConstructor!!.parameters) {
                assertEquals("$name.${parameter.name} nullability", parameter.type.isMarkedNullable && writesNulls,
                    schema["properties"][parameter.name].path("nullable").asBoolean(false))
            }
            if (json.has("@class")) assertEquals("@class", schema.path("discriminator").path("propertyName").asText())
        }
    }
}
