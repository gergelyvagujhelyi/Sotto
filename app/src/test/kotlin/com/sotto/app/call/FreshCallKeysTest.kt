package com.sotto.app.call

import com.sotto.app.crypto.AndroidClassicalKeyAgreement
import com.sotto.app.crypto.BouncyCastlePqcProvider
import com.sotto.app.crypto.ClassicalKeyAgreement
import com.sotto.app.crypto.KemEncapsulation
import com.sotto.app.crypto.KemKeyPair
import com.sotto.app.crypto.PqcProvider
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.util.Base64

/** The key of one call's audio, between two real sides (X25519 + ML-KEM-768). */
class FreshCallKeysTest {
    /** Every secret the two sides handled, to check that nothing is left. */
    private val secrets = mutableListOf<ByteArray>()
    private lateinit var keys: FreshCallKeys

    private var kemWorks = true

    @Before
    fun setup() {
        com.sotto.app.crypto.installBouncyCastle()
        val classical = AndroidClassicalKeyAgreement()
        val pqc = BouncyCastlePqcProvider()
        keys = FreshCallKeys(
            object : ClassicalKeyAgreement by classical {
                override fun generateKeyAgreementKeyPair() = classical.generateKeyAgreementKeyPair().also { secrets += it.second }
                override fun agree(privateKey: ByteArray, remotePublicKey: ByteArray) =
                    classical.agree(privateKey, remotePublicKey).also { secrets += it }
            },
            object : PqcProvider by pqc {
                override fun generateKemKeyPair(): KemKeyPair = if (!kemWorks) error("no ML-KEM") else pqc.generateKemKeyPair().also { secrets += it.decapsulationKey }
                override fun encapsulate(encapsulationKey: ByteArray): KemEncapsulation =
                    pqc.encapsulate(encapsulationKey).also { secrets += it.sharedSecret }
                override fun decapsulate(ciphertext: ByteArray, decapsulationKey: ByteArray) =
                    pqc.decapsulate(ciphertext, decapsulationKey).also { secrets += it }
            },
        )
    }

    private fun call(
        id: String = "id.1",
        caller: ByteArray = ByteArray(32) { 1 },
        callee: ByteArray = ByteArray(32) { 2 },
        mediaKey: ByteArray = ByteArray(32) { 3 },
    ) = FreshCallKeys.Call(id, caller, callee, mediaKey)

    private fun nothingLeft() = secrets.isNotEmpty() && secrets.all { s -> s.all { it == 0.toByte() } }

    private fun refused(block: () -> Unit) {
        try {
            block()
        } catch (_: SecurityException) {
            assertTrue("one-time secrets wiped", nothingLeft())
            return
        }
        fail("not refused")
    }

    /** [text] with one bit of its last byte changed. */
    private fun changed(text: String): String {
        val bytes = Base64.getDecoder().decode(text)
        bytes[bytes.size - 1] = (bytes.last().toInt() xor 1).toByte()
        return Base64.getEncoder().encodeToString(bytes)
    }

    @Test
    fun `both sides get the same key, and nothing else is left`() {
        val mine = keys.start()
        val theirs = keys.answer(mine.offer, call())
        val key = keys.finish(mine, theirs.answer, call())
        assertArrayEquals(theirs.mediaKey, key)
        assertEquals(32, key.size)
        assertFalse(key.all { it == 0.toByte() })
        assertTrue(nothingLeft())
    }

    @Test
    fun `the same long-term keys and call id give another key each time`() {
        val seen = List(3) {
            val mine = keys.start()
            keys.finish(mine, keys.answer(mine.offer, call()).answer, call()).toList()
        }
        assertEquals(3, seen.toSet().size)
    }

    @Test
    fun `the long-term keys and all the signals don't open it without a one-time key`() {
        val mine = keys.start()
        val offer = mine.offer
        val theirs = keys.answer(offer, call())
        // Everything but the caller's one-time private keys, for which the attacker has its own.
        val attacker = keys.start()
        mine.wipe()
        refused { keys.finish(attacker, theirs.answer, call()) }
        // Or answering the recorded offer anew: another key.
        assertFalse(keys.answer(offer, call()).mediaKey.contentEquals(theirs.mediaKey))
    }

    @Test
    fun `whatever differs between the two sides ends the call`() {
        val others = listOf(
            call(id = "id.2"),
            call(caller = ByteArray(32) { 9 }),
            call(callee = ByteArray(32) { 9 }),
            call(caller = ByteArray(32) { 2 }, callee = ByteArray(32) { 1 }),
            call(mediaKey = ByteArray(32) { 9 }),
        )
        for (other in others) {
            val mine = keys.start()
            val theirs = keys.answer(mine.offer, call())
            refused { keys.finish(mine, theirs.answer, other) }
        }
    }

    @Test
    fun `anything changed in the answer ends the call`() {
        val x = keys.start().also { it.wipe() }.offer.x
        val changes = listOf<(FreshKeys) -> FreshKeys>(
            { it.copy(x = x) },
            { it.copy(kem = changed(it.kem)) },
            { it.copy(mac = changed(it.mac!!)) },
            { it.copy(mac = null) },
            { it.copy(mac = "") },
            { it.copy(v = 2) },
            { it.copy(v = 0) },
            { it.copy(x = "") },
            { it.copy(x = "not base64") },
            { it.copy(kem = "") },
            { it.copy(kem = it.kem.dropLast(8)) },
        )
        for (change in changes) {
            val mine = keys.start()
            val theirs = keys.answer(mine.offer, call())
            refused { keys.finish(mine, change(theirs.answer), call()) }
        }
    }

    @Test
    fun `an offer the callee got otherwise than sent ends the call`() {
        val mine = keys.start()
        val other = keys.start().also { it.wipe() }.offer
        val theirs = keys.answer(mine.offer.copy(x = other.x), call())
        refused { keys.finish(mine, theirs.answer, call()) }
        val again = keys.start()
        val answer = keys.answer(again.offer.copy(kem = other.kem), call())
        refused { keys.finish(again, answer.answer, call()) }
    }

    @Test
    fun `an unusable offer is refused`() {
        val pqc = BouncyCastlePqcProvider()
        val offer = keys.start().also { it.wipe() }.offer
        val zeroX = Base64.getDecoder().decode(offer.x).also { it.fill(0, it.size - 32, it.size) }
        val other512 = java.security.KeyPairGenerator.getInstance("ML-KEM", "BC").run {
            initialize(org.bouncycastle.jcajce.spec.MLKEMParameterSpec.ml_kem_512)
            generateKeyPair().public.encoded
        }
        // A key of the right length whose numbers are out of range (FIPS 203's check).
        val outOfRange = Base64.getDecoder().decode(offer.kem).also { it.fill(-1, 22, 22 + 1152) }
        for (bad in listOf(
            offer.copy(v = 2),
            offer.copy(x = ""),
            offer.copy(x = Base64.getEncoder().encodeToString(zeroX)),
            offer.copy(kem = ""),
            offer.copy(kem = Base64.getEncoder().encodeToString(other512)),
            offer.copy(kem = Base64.getEncoder().encodeToString(pqc.generateSigningKeyPair().publicKey)),
            offer.copy(kem = Base64.getEncoder().encodeToString(outOfRange)),
        )) refused { keys.answer(bad, call()) }
    }

    @Test
    fun `nothing is left when the caller's keys can't all be made`() {
        kemWorks = false
        try {
            keys.start()
            fail("made without ML-KEM")
        } catch (_: IllegalStateException) {
        }
        assertTrue(nothingLeft())
    }

    @Test
    fun `the callee's part wipes its secrets too`() {
        val offer = keys.start().also { it.wipe() }.offer
        secrets.clear()
        keys.answer(offer, call())
        assertTrue(nothingLeft())
    }
}
