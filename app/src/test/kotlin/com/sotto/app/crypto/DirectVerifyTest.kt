package com.sotto.app.crypto

import org.bouncycastle.jcajce.spec.MLDSAParameterSpec
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.Security
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Properties

/**
 * A signature is checked straight on the key bytes, as it is made (RawKeyCrypto,
 * BouncyCastlePqcProvider.sign). The JCA path looks the algorithm up in the security providers
 * and builds key objects first. In a newly started app that made the first Ed25519 check take
 * 0.68 s and the first ML-DSA check 0.35 s on a Galaxy Note 9, on the main thread, before a call
 * that a push announced could ring. What is accepted and what is refused must stay exactly the same.
 */
class DirectVerifyTest {
    private val classical = AndroidClassicalKeyAgreement()
    private val pqc = BouncyCastlePqcProvider()
    private val random = SecureRandom()

    @Before
    fun setup() {
        if (Security.getProvider(BouncyCastleProvider.PROVIDER_NAME) == null) Security.addProvider(BouncyCastleProvider())
    }

    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }

    /**
     * With Bouncy Castle taken out of the security providers, and put back where it was. For the
     * whole test JVM: fine while test classes run one after another, as they do here.
     */
    private fun <T> withoutBouncyCastle(block: () -> T): T {
        val providers = Security.getProviders()
        val position = providers.indexOfFirst { it.name == BouncyCastleProvider.PROVIDER_NAME } + 1
        val bouncyCastle = providers[position - 1]
        Security.removeProvider(BouncyCastleProvider.PROVIDER_NAME)
        try {
            return block()
        } finally {
            if (Security.getProvider(BouncyCastleProvider.PROVIDER_NAME) == null) Security.insertProviderAt(bouncyCastle, position)
        }
    }

    /** How a check ended: accepted, refused, or the name of what it threw (a key that can't be read). */
    private fun outcome(check: () -> Boolean): String = try {
        check().toString()
    } catch (e: Exception) {
        e.javaClass.simpleName
    }

    private fun appEd25519(data: ByteArray, signature: ByteArray, publicKey: ByteArray): String =
        outcome { classical.verify(data, signature, publicKey) }

    /** The JCA path as AndroidClassicalKeyAgreement.verify always took it. */
    private fun jcaEd25519(data: ByteArray, signature: ByteArray, publicKey: ByteArray): String = outcome {
        val check = Signature.getInstance("Ed25519", "BC")
        check.initVerify(KeyFactory.getInstance("Ed25519", "BC").generatePublic(X509EncodedKeySpec(publicKey)))
        check.update(data)
        check.verify(signature)
    }

    private fun appMlDsa(data: ByteArray, signature: ByteArray, publicKey: ByteArray): String =
        outcome { pqc.verify(data, signature, publicKey) }

    /** The JCA path as BouncyCastlePqcProvider.verify always took it. */
    private fun jcaMlDsa(data: ByteArray, signature: ByteArray, publicKey: ByteArray): String = outcome {
        val check = Signature.getInstance("ML-DSA", "BC")
        check.initVerify(KeyFactory.getInstance("ML-DSA", "BC").generatePublic(X509EncodedKeySpec(publicKey)))
        check.update(data)
        check.verify(signature)
    }

    @Test
    fun `an Ed25519 signature is checked without a look into the security providers`() {
        val (public, private) = classical.generateSigningKeyPair()
        val offer = "call_offer".toByteArray()
        val signature = rawEd25519Sign(private, offer)!!
        withoutBouncyCastle {
            assertTrue(classical.verify(offer, signature, public))
            assertFalse(classical.verify("call_hangup".toByteArray(), signature, public))
        }
    }

    @Test
    fun `an ML-DSA signature is checked without a look into the security providers`() {
        val keys = pqc.generateSigningKeyPair()
        val offer = "call_offer".toByteArray()
        val signature = pqc.sign(offer, keys.privateKey)
        withoutBouncyCastle {
            assertTrue(pqc.verify(offer, signature, keys.publicKey))
            assertFalse(pqc.verify("call_hangup".toByteArray(), signature, keys.publicKey))
        }
    }

    @Test
    fun `Ed25519 checked directly accepts and refuses exactly what the JCA path does`() {
        repeat(40) { i ->
            val (public, private) = classical.generateSigningKeyPair()
            val data = ByteArray(i * 5) { (it * 31 + i).toByte() }
            val signature = rawEd25519Sign(private, data)!!
            assertEquals("true", appEd25519(data, signature, public))
            // Anything changed anywhere: the signature's two halves, the message, the key.
            val changed = listOf(
                Triple(data, signature.copyOf().also { it[i % 32] = (it[i % 32] + 1).toByte() }, public),
                Triple(data, signature.copyOf().also { it[32 + i % 32] = (it[32 + i % 32] + 1).toByte() }, public),
                Triple(data + 1, signature, public),
                Triple(data, signature, public.copyOf().also { it[12 + i % 32] = (it[12 + i % 32] + 1).toByte() }),
                Triple(data, signature.copyOf(63), public),
                Triple(data, signature + 0, public),
                Triple(data, ByteArray(0), public),
                Triple(data, signature, classical.generateSigningKeyPair().first),
            )
            for ((d, s, k) in changed) assertEquals(jcaEd25519(d, s, k), appEd25519(d, s, k))
            assertEquals("false", appEd25519(data + 1, signature, public))
            assertEquals("false", appEd25519(data, signature, classical.generateSigningKeyPair().first))
        }
    }

    @Test
    fun `Ed25519 checked directly agrees with the JCA path on keys and signatures made to slip through`() {
        val header = "302a300506032b6570032100"
        // Points of small order, encodings that aren't the shortest, values off the curve.
        val points = listOf(
            "0100000000000000000000000000000000000000000000000000000000000000",
            "ecffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff7f",
            "0000000000000000000000000000000000000000000000000000000000000000",
            "0000000000000000000000000000000000000000000000000000000000000080",
            "c7176a703d4dd84fba3c0b760d10670f2a2053fa2c39ccc64ec7fd7792ac037a",
            "c7176a703d4dd84fba3c0b760d10670f2a2053fa2c39ccc64ec7fd7792ac03fa",
            "26e8958fc2b227b045c3f489f2ef98f0d5dfac05d3c63339b13802886d53fc05",
            "26e8958fc2b227b045c3f489f2ef98f0d5dfac05d3c63339b13802886d53fc85",
            "edffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff7f",
            "eeffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff7f",
            "0100000000000000000000000000000000000000000000000000000000000080",
            "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff",
            "0200000000000000000000000000000000000000000000000000000000000000",
        )
        val (public, private) = classical.generateSigningKeyPair()
        val messages = listOf(ByteArray(0), "a".toByteArray(), ByteArray(32) { it.toByte() })
        var tried = 0
        for (message in messages) {
            val honest = rawEd25519Sign(private, message)!!
            val signatures = points.map { hex(it) + ByteArray(32) } + // such a point as R, with S = 0
                listOf(ByteArray(64), honest, ByteArray(32) { 0xff.toByte() } + honest.copyOfRange(32, 64))
            for (point in points) {
                val key = hex(header + point)
                for (signature in signatures) {
                    assertEquals("key $point", jcaEd25519(message, signature, key), appEd25519(message, signature, key))
                    tried++
                }
            }
            // An honest key with such a point as R.
            for (signature in signatures) assertEquals(jcaEd25519(message, signature, public), appEd25519(message, signature, public))
            // The same signature with its second half written another way (S + L): refused by both.
            val order = BigInteger("7237005577332262213973186563042994240857116359379907606001950938285454250989")
            val s = BigInteger(1, honest.copyOfRange(32, 64).reversedArray()) + order
            val longer = s.toByteArray().reversedArray().copyOf(32)
            val other = honest.copyOf(32) + longer
            assertEquals(jcaEd25519(message, other, public), appEd25519(message, other, public))
            assertEquals("false", appEd25519(message, other, public))
        }
        assertTrue(tried > 500)
    }

    @Test
    fun `an Ed25519 key that isn't in our encoding is handled as before`() {
        val (public, private) = classical.generateSigningKeyPair()
        val data = "x".toByteArray()
        val signature = rawEd25519Sign(private, data)!!
        // The bare 32 bytes, or the right bytes after another header: not an X.509 Ed25519 key.
        val bare = public.copyOfRange(12, 44)
        val otherHeader = public.copyOf().also { it[8] = 0x71 }
        for (key in listOf(bare, otherHeader, ByteArray(0), public + 0)) {
            assertEquals(jcaEd25519(data, signature, key), appEd25519(data, signature, key))
            assertTrue(appEd25519(data, signature, key) != "true")
        }
    }

    @Test
    fun `ML-DSA checked directly accepts and refuses exactly what the JCA path does`() {
        repeat(6) { i ->
            val keys = pqc.generateSigningKeyPair()
            val data = ByteArray(40 + i * 100) { (it * 7 + i).toByte() }
            val signature = pqc.sign(data, keys.privateKey)
            assertEquals("true", appMlDsa(data, signature, keys.publicKey))
            assertEquals("true", jcaMlDsa(data, signature, keys.publicKey))
            val changed = mutableListOf(
                Triple(data + 1, signature, keys.publicKey),
                Triple(data, signature.copyOf(signature.size - 1), keys.publicKey),
                Triple(data, signature + 0, keys.publicKey),
                Triple(data, ByteArray(0), keys.publicKey),
                Triple(data, ByteArray(signature.size), keys.publicKey),
                Triple(data, signature, pqc.generateSigningKeyPair().publicKey),
                Triple(data, signature, keys.publicKey.copyOf(keys.publicKey.size - 1)),
                Triple(data, signature, keys.publicKey + 0),
                Triple(data, signature, keys.publicKey.copyOf().also { it[5] = 0x0c }), // another header
                Triple(data, signature, ByteArray(0)),
            )
            // One byte changed in each part of the signature and of the key.
            for (at in listOf(0, 31, 32, 1000, signature.size / 2, signature.size - 100, signature.size - 1)) {
                changed += Triple(data, signature.copyOf().also { it[at] = (it[at] + 1).toByte() }, keys.publicKey)
            }
            for (at in listOf(22, 53, 54, 1000, keys.publicKey.size - 1)) {
                changed += Triple(data, signature, keys.publicKey.copyOf().also { it[at] = (it[at] + 1).toByte() })
            }
            for ((d, s, k) in changed) {
                assertEquals(jcaMlDsa(d, s, k), appMlDsa(d, s, k))
                assertTrue(appMlDsa(d, s, k) != "true")
            }
        }
    }

    @Test
    fun `an ML-DSA key of another strength is still checked, through the JCA path`() {
        for (spec in listOf(MLDSAParameterSpec.ml_dsa_44, MLDSAParameterSpec.ml_dsa_87)) {
            val pair = KeyPairGenerator.getInstance("ML-DSA", "BC").apply { initialize(spec, random) }.generateKeyPair()
            val data = "x".toByteArray()
            val signature = Signature.getInstance("ML-DSA", "BC").run {
                initSign(pair.private)
                update(data)
                sign()
            }
            assertTrue(pqc.verify(data, signature, pair.public.encoded))
            assertEquals("false", appMlDsa(data + 1, signature, pair.public.encoded))
        }
    }

    @Test
    fun `the keys phones already hold are in the encoding that is checked directly`() {
        // Made by Bouncy Castle 1.79 (bc179-keys.properties), and one made now.
        val old = Properties().apply {
            val tried = listOf("src/test/resources/bc179-keys.properties", "app/src/test/resources/bc179-keys.properties")
            val file = tried.map(::File).firstOrNull { it.exists() } ?: error("bc179-keys.properties not found")
            file.inputStream().use { load(it) }
        }
        val mlDsaHeader = hex("308207b2300b0609608648016503040312038207a100")
        for (key in listOf(hex(old.getProperty("dsaPublic")), pqc.generateSigningKeyPair().publicKey)) {
            assertEquals(mlDsaHeader.size + 1952, key.size)
            assertTrue(key.copyOf(mlDsaHeader.size).contentEquals(mlDsaHeader))
        }
        // Ed25519: made by 1.79, by 1.77, and now.
        val ed25519Header = hex("302a300506032b6570032100")
        for (key in listOf(hex(old.getProperty("edPublic")), hex(old.getProperty("ed177Public")), classical.generateSigningKeyPair().first)) {
            assertEquals(ed25519Header.size + 32, key.size)
            assertTrue(key.copyOf(ed25519Header.size).contentEquals(ed25519Header))
        }
        // And the old signatures still verify, without a look into the security providers.
        val message = hex(old.getProperty("message"))
        withoutBouncyCastle {
            assertTrue(pqc.verify(message, hex(old.getProperty("dsaSignature")), hex(old.getProperty("dsaPublic"))))
            assertTrue(classical.verify(message, hex(old.getProperty("edSignature")), hex(old.getProperty("edPublic"))))
            assertTrue(classical.verify(message, hex(old.getProperty("ed177Signature")), hex(old.getProperty("ed177Public"))))
            assertFalse(classical.verify(message, hex(old.getProperty("edSignature")), hex(old.getProperty("ed177Public"))))
        }
    }
}
