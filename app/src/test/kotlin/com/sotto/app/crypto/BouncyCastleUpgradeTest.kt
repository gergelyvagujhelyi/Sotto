package com.sotto.app.crypto

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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
        val tried = listOf("src/test/resources/bc179-keys.properties", "app/src/test/resources/bc179-keys.properties")
        val file = tried.map(::File).firstOrNull { it.exists() }
            ?: error("bc179-keys.properties not found (tried $tried from ${File(".").absolutePath})")
        file.inputStream().use { load(it) }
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
    fun `new private keys keep 1_79's seed-only form byte for byte, so they can still be wiped after use`() {
        val kem = provider.generateKemKeyPair().decapsulationKey
        val dsa = provider.generateSigningKeyPair().privateKey
        // The whole header, not just the size: 1.80+ tags the seed differently at the same length.
        assertArrayEquals(key("kemPrivate").copyOf(22), kem.copyOf(22))
        assertArrayEquals(key("dsaPrivate").copyOf(22), dsa.copyOf(22))
        assertEquals(key("kemPrivate").size, kem.size)
        assertEquals(key("dsaPrivate").size, dsa.size)
        // And the wipeable path reads them, old and new.
        assertNotNull(provider.seedOf(kem, BouncyCastlePqcProvider.ML_KEM_768_PKCS8_HEADER, 64))
        assertNotNull(provider.seedOf(dsa, BouncyCastlePqcProvider.ML_DSA_65_PKCS8_HEADER, 32))
        assertNotNull(provider.seedOf(key("kemPrivate"), BouncyCastlePqcProvider.ML_KEM_768_PKCS8_HEADER, 64))
        assertNotNull(provider.seedOf(key("dsaPrivate"), BouncyCastlePqcProvider.ML_DSA_65_PKCS8_HEADER, 32))
    }

    @Test
    fun `an ML-KEM key in Bouncy Castle 1_80+'s own seed-only form also takes the wipeable path, and works`() {
        val kp = java.security.KeyPairGenerator.getInstance("ML-KEM", "BC").apply {
            initialize(org.bouncycastle.jcajce.spec.MLKEMParameterSpec.ml_kem_768)
        }.generateKeyPair()
        val since180 = (kp.private as org.bouncycastle.jcajce.interfaces.MLKEMPrivateKey).getPrivateKey(true).encoded
        assertEquals(0x80.toByte(), since180[20]) // the [0] tag, where 1.79 has 0x04
        assertNotNull(provider.seedOf(since180, BouncyCastlePqcProvider.ML_KEM_768_PKCS8_HEADER, 64))
        val encapsulated = provider.encapsulate(kp.public.encoded)
        assertArrayEquals(encapsulated.sharedSecret, provider.decapsulate(encapsulated.ciphertext, since180))
    }

    @Test
    fun `an ML-DSA key in Bouncy Castle 1_80+'s own seed-only form also takes the wipeable path, and works`() {
        val kp = java.security.KeyPairGenerator.getInstance("ML-DSA", "BC").apply {
            initialize(org.bouncycastle.jcajce.spec.MLDSAParameterSpec.ml_dsa_65)
        }.generateKeyPair()
        val since180 = (kp.private as org.bouncycastle.jcajce.interfaces.MLDSAPrivateKey).getPrivateKey(true).encoded
        assertEquals(0x80.toByte(), since180[20]) // the [0] tag, where 1.79 has 0x04
        assertNotNull(provider.seedOf(since180, BouncyCastlePqcProvider.ML_DSA_65_PKCS8_HEADER, 32))
        val signature = provider.sign(key("message"), since180)
        assertTrue(provider.verify(key("message"), signature, kp.public.encoded))
    }
}
