package com.sotto.app.call

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * A call's signals (the offer, the answer, connection details) are encrypted under a key made
 * for that call. Like every other key of Sotto's it must leave no copy that can't be wiped: a
 * JCA key object (SecretKeySpec) is one, which is why messages are sealed with WipingCrypto's
 * own AES-GCM.
 */
class CallKeyHygieneTest {
    private val key = ByteArray(32) { (it * 5 + 1).toByte() }
    private val offer = """{"sdp":"v=0\r\no=- 4611731400430051336 2 IN IP4 127.0.0.1","caps":3}"""

    /** As an older Sotto seals and opens a signal: through the JCA. */
    private fun jca(mode: Int, nonce: ByteArray) = Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
    }

    @Test
    fun `no call code uses javax crypto, whose key objects keep a copy of the key`() {
        val sources = File("src/main/kotlin/com/sotto/app/call").walkTopDown().filter { it.extension == "kt" }.toList()
        assertTrue("source tree not found from ${File(".").absolutePath}", sources.isNotEmpty())
        val offenders = sources.flatMap { file ->
            file.readLines().mapIndexedNotNull { i, line ->
                // In code, imported or written out in full; a comment may name it.
                val code = line.trimStart().let { !it.startsWith("*") && !it.startsWith("//") && !it.startsWith("/*") }
                if (code && "javax.crypto" in line) "${file.name}:${i + 1}" else null
            }
        }
        assertEquals("use CallSignalCrypto.kt, or WipingCrypto.kt's functions, instead", emptyList<String>(), offenders)
    }

    @Test
    fun `a signal sealed here is what an older Sotto makes, and each opens the other's`() {
        val (nonce, sealed) = sealCallSignal(key.copyOf(), offer)
        assertEquals(CALL_SIGNAL_NONCE_BYTES, nonce.size)
        assertEquals(12, nonce.size)
        // The same bytes as the JCA gives for this key, nonce and text: a 128-bit tag, nothing bound.
        assertArrayEquals(jca(Cipher.ENCRYPT_MODE, nonce).doFinal(offer.toByteArray()), sealed)
        assertEquals(offer, String(jca(Cipher.DECRYPT_MODE, nonce).doFinal(sealed)))
        // And one an older Sotto sealed opens here.
        val theirNonce = ByteArray(12) { (it + 3).toByte() }
        val theirs = jca(Cipher.ENCRYPT_MODE, theirNonce).doFinal(offer.toByteArray())
        assertEquals(offer, openCallSignal(key.copyOf(), theirNonce, theirs))
    }

    @Test
    fun `call keys are derived exactly as with Bouncy Castle's KMAC, as older apps do`() {
        val random = java.util.Random(1)
        fun bytes(size: Int) = ByteArray(size).also(random::nextBytes)
        // Around the hash's block of 136 bytes, up to the 255 the library takes.
        for (ikm in listOf(1, 31, 32, 64, 108, 130, 131, 132, 133, 135, 136, 137, 255)) {
            for (salt in listOf(0, 32, 50, 136)) for (length in listOf(32, 64, 200)) {
                val key = bytes(ikm)
                val x = bytes(salt)
                val info = bytes(1 + random.nextInt(40))
                val kmac = org.bouncycastle.crypto.macs.KMAC(256, info)
                kmac.init(org.bouncycastle.crypto.params.KeyParameter(key))
                kmac.update(x, 0, x.size)
                val expected = ByteArray(length).also { kmac.doFinal(it, 0, length) }
                assertArrayEquals("ikm $ikm, salt $salt, length $length", expected, shake256Kdf(key, x, info, length))
            }
        }
    }

    @Test
    fun `the hash call keys go through keeps nothing after its reset`() {
        val hash = org.bouncycastle.crypto.digests.CSHAKEDigest(256, "KMAC".toByteArray(), "info".toByteArray())
        fun field(name: String) = org.bouncycastle.crypto.digests.KeccakDigest::class.java.getDeclaredField(name)
            .apply { isAccessible = true }.get(hash)
        val state = (field("state") as LongArray).toList()
        val queue = field("dataQueue") as ByteArray
        hash.update(key, 0, key.size)
        assertTrue("the key goes through here", queue.toList().windowed(key.size).any { it == key.toList() })
        hash.reset()
        assertEquals(state, (field("state") as LongArray).toList())
        assertTrue(queue.toList().windowed(8).none { w -> key.toList().windowed(8).any { it == w } })
    }

    @Test
    fun `every signal gets a nonce of its own`() {
        val random = SecureRandom()
        val nonces = List(50) { sealCallSignal(key.copyOf(), offer, random).first.toList() }
        assertEquals(50, nonces.toSet().size)
        assertNotEquals(sealCallSignal(key.copyOf(), offer).second.toList(), sealCallSignal(key.copyOf(), offer).second.toList())
    }

    @Test
    fun `the call's key is wiped when a signal is sealed, opened, or refused`() {
        val wiped = ByteArray(32)
        val sealing = key.copyOf()
        val (nonce, sealed) = sealCallSignal(sealing, offer)
        assertArrayEquals(wiped, sealing)

        val opening = key.copyOf()
        openCallSignal(opening, nonce, sealed)
        assertArrayEquals(wiped, opening)

        // One that was changed on the way, and one cut short: refused, and the key still wiped.
        for (bad in listOf(sealed.copyOf().also { it[5] = (it[5] + 1).toByte() }, sealed.copyOf(10), ByteArray(0))) {
            val refusing = key.copyOf()
            try {
                openCallSignal(refusing, nonce, bad)
                fail("a changed signal must not open")
            } catch (_: SecurityException) {
            }
            assertArrayEquals(wiped, refusing)
        }
        // A key that can't be used at all (not an AES key's length): refused, and wiped.
        val short = ByteArray(5) { 1 }
        try {
            sealCallSignal(short, offer)
            fail("a 5-byte key must not seal")
        } catch (_: Exception) {
        }
        assertArrayEquals(ByteArray(5), short)
    }
}
