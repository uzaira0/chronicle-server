package com.openlattice.chronicle.configuration

import com.geekbeast.mappers.mappers.ObjectMappers
import org.junit.Assert.assertEquals
import org.junit.Test

class MobileApiSecurityConfigTest {
    @Test
    fun mobileSecurityBindsOnlyEnrollmentAndInternalWebSettings() {
        val mapper = ObjectMappers.getJsonMapper()
        val properties = mapper.deserializationConfig.introspect(mapper.constructType(MobileSecurityConfiguration::class.java))
            .findProperties().filter { it.couldDeserialize() }.map { it.name }.toSet()

        assertEquals(setOf("internal-web-secret", "public-base-url", "reviewer-enrollment"), properties)
    }
}
