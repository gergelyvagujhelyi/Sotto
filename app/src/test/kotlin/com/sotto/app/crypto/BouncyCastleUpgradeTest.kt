package com.sotto.app.crypto

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Properties

/**
 * Keys every phone already stores were made by Bouncy Castle 1.79 (bc179-keys.properties: random
 * test keys, made with this app's BouncyCastlePqcProvider on 1.79). After a Bouncy Castle update
 * they must still decapsulate, sign and verify, and new keys must keep the public key encoding the
 * relay checks (SPKI: 22-byte header + raw key) and other phones read.
 */
class BouncyCastleUpgradeTest {
    private val provider = BouncyCastlePqcProvider()
    private val old: Map<String, ByteArray> = Properties().apply {
        // Read by path (the build's packaging rules keep .properties off the test classpath).
        listOf("src/test/resources/bc179-keys.properties", "app/src/test/resources/bc179-keys.properties")
            .map(::File).first { it.exists() }.inputStream().use { load(it) }
    }.let { props -> props.stringPropertyNames().associateWith { hex(props.getProperty(it)) } }

    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
    private fun key(name: String) = old.getValue(name).copyOf()

    @Test
    fun `an ML-KEM key made by 1_79 still decapsulates what was encapsulated to it`() {
        assertArrayEquals(key("kemSecret"), provider.decapsulate(key("kemCiphertext"), key("kemPrivate")))
        val fresh = provider.encapsulate(key("kemPublic"))
        assertArrayEquals(fresh.sharedSecret, provider.decapsulate(fresh.ciphertext, key("kemPrivate")))
    }

    @Test
    fun `an ML-DSA key made by 1_79 still signs, and its old signatures still verify`() {
        assertTrue(provider.verify(key("message"), key("dsaSignature"), key("dsaPublic")))
        val signature = provider.sign(key("message"), key("dsaPrivate"))
        assertTrue(provider.verify(key("message"), signature, key("dsaPublic")))
    }

    @Test
    fun `new keys keep the public key encoding the relay checks`() {
        val kem = provider.generateKemKeyPair()
        assertEquals(1206, kem.encapsulationKey.size)
        assertArrayEquals(key("kemPublic").copyOf(22), kem.encapsulationKey.copyOf(22))
        val dsa = provider.generateSigningKeyPair()
        assertEquals(1974, dsa.publicKey.size)
        assertArrayEquals(key("dsaPublic").copyOf(22), dsa.publicKey.copyOf(22))
        // And they work with keys made by 1.79: an old phone and a new one talk to each other.
        assertTrue(provider.verify(key("message"), provider.sign(key("message"), dsa.privateKey.copyOf()), dsa.publicKey))
        val toNew = provider.encapsulate(kem.encapsulationKey)
        assertArrayEquals(toNew.sharedSecret, provider.decapsulate(toNew.ciphertext, kem.decapsulationKey.copyOf()))
    }

    @Test
    fun `new private keys keep the seed-only form, so they can still be wiped after use`() {
        assertEquals(old.getValue("kemPrivate").size, provider.generateKemKeyPair().decapsulationKey.size)
        assertEquals(old.getValue("dsaPrivate").size, provider.generateSigningKeyPair().privateKey.size)
    }
}
