package com.openlattice.chronicle.configuration

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class VaultSecretProviderTest {
    @Test
    fun `malformed Vault endpoint prevents startup when enabled`() {
        val config = VaultConfiguration(address = "https://[", enabled = true, token = "fixture")

        val failure = assertThrows(IllegalStateException::class.java) { VaultSecretProvider(config) }

        assertTrue(failure.cause is IllegalArgumentException)
    }

    @Test
    fun `disabled Vault leaves secret lookup to the caller`() {
        val provider = VaultSecretProvider(VaultConfiguration(address = "https://["))

        assertFalse(provider.isAvailable())
        assertNull(provider.getDatabasePassword())
    }
}
