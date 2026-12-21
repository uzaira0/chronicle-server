package com.openlattice.chronicle.filters

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The server orders release names as the self-host updater does. Both read server-release-order.json:
 * tests/selfhost-py/test_release_order.py gives the same names to `version_key`.
 */
class ServerReleaseTest {
    private val vectors: JsonNode = ObjectMapper().readTree(
        requireNotNull(javaClass.classLoader.getResource("server-release-order.json")),
    )

    private fun release(name: String): ServerRelease = requireNotNull(ServerRelease.parse(name)) { "$name has no place" }

    @Test
    fun namesOrderAsTheUpdaterOrdersThem() {
        val names = vectors["ascending"].map(JsonNode::asText)
        assertTrue(names.size > 10)
        for (older in names.indices) {
            for (newer in older + 1 until names.size) {
                assertTrue("${names[older]} < ${names[newer]}", release(names[older]) < release(names[newer]))
                assertTrue("${names[newer]} > ${names[older]}", release(names[newer]) > release(names[older]))
            }
            assertEquals(names[older], 0, release(names[older]).compareTo(release(names[older])))
        }
    }

    @Test
    fun aLeadingVAndBuildDataDoNotOrder() {
        for (pair in vectors["same"]) {
            val (left, right) = pair.map(JsonNode::asText)
            assertEquals("$left = $right", 0, release(left).compareTo(release(right)))
            assertEquals(release(left), release(right))
            assertEquals(release(left).hashCode(), release(right).hashCode())
        }
    }

    @Test
    fun aNameOfAnotherShapeHasNoPlaceInTheOrder() {
        assertNull(ServerRelease.parse(null))
        for (name in vectors["unordered"].map(JsonNode::asText)) {
            assertNull("'$name' must not order", ServerRelease.parse(name))
        }
    }

    @Test
    fun aNameLongerThanAnyServerSendsHasNoPlace() {
        val longest = "1.2.3-" + "a".repeat(ServerRelease.MAX_LENGTH - 6)
        assertNotNull(ServerRelease.parse(longest))
        assertNull(ServerRelease.parse(longest + "a"))
    }
}
