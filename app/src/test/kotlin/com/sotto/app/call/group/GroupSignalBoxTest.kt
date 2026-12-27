package com.sotto.app.call.group

import com.sotto.app.call.CallKeyDerivation
import com.sotto.app.crypto.AndroidClassicalKeyAgreement
import com.sotto.app.crypto.BouncyCastlePqcProvider
import com.sotto.app.crypto.KeyManager
import com.sotto.app.crypto.VerifiedKeys
import com.sotto.app.domain.repository.KeyPair
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Group call signals between real sides (X25519 + ML-KEM-768). */
class GroupSignalBoxTest {
    private val classical = AndroidClassicalKeyAgreement()
    private lateinit var pqc: BouncyCastlePqcProvider
    private val join = GroupCallPayload(kind = GroupCallPayload.JOIN, groupId = "0123456789abcdef0123456789abcdef", sentAt = 1)

    @Before
    fun setup() {
        com.sotto.app.crypto.installBouncyCastle()
        pqc = BouncyCastlePqcProvider()
    }

    private inner class Side(val userId: String) {
        private val sign = classical.generateSigningKeyPair()
        private val ka = classical.generateKeyAgreementKeyPair()
        private val kem = pqc.generateKemKeyPair()
        private val keyManager = mockk<KeyManager>(relaxed = true)
        val box: GroupSignalBox
        val verified = VerifiedKeys(userId, ka.first, sign.first, kem.encapsulationKey, ByteArray(0))

        init {
            every { keyManager.loadIdentityKeyPair() } answers {
                KeyPair(sign.first.copyOf(), sign.second.copyOf(), ka.first.copyOf(), ka.second.copyOf())
            }
            every { keyManager.getPqcDecapsulationKey() } answers { kem.decapsulationKey.copyOf() }
            every { keyManager.getPqcEncapsulationKey() } answers { kem.encapsulationKey }
            every { keyManager.getMlDsaPublicKey() } answers { null }
            box = GroupSignalBox(CallKeyDerivation(keyManager, classical, pqc))
        }
    }

    private val astrid by lazy { Side("astrid") }
    private val bjorn by lazy { Side("bjorn") }
    private val cecilia by lazy { Side("cecilia") }

    private fun fails(block: () -> Unit) = assertTrue(runCatching(block).isFailure)

    @Test
    fun `each signal opens by itself, either way, and both sides have the same key for the audio`() {
        for ((from, to) in listOf(astrid to bjorn, bjorn to astrid, astrid to bjorn)) {
            val sealed = from.box.seal(to.verified, "c.1", join)
            val opened = to.box.open(from.verified, "c.1", sealed.payload, sealed.kemCiphertext)
            assertEquals(join, opened.payload)
            assertArrayEquals(sealed.link.mediaKey, opened.link.mediaKey)
            assertArrayEquals(sealed.link.myFingerprint, opened.link.peerFingerprint)
            assertArrayEquals(sealed.link.peerFingerprint, opened.link.myFingerprint)
        }
    }

    @Test
    fun `two signals never have the same key`() {
        val one = astrid.box.seal(bjorn.verified, "c.1", join)
        val two = astrid.box.seal(bjorn.verified, "c.1", join)
        assertFalse(one.link.mediaKey.contentEquals(two.link.mediaKey))
    }

    @Test
    fun `another member, another call or another sender can't pass for the right one`() {
        val sealed = astrid.box.seal(bjorn.verified, "c.1", join)
        fails { cecilia.box.open(astrid.verified, "c.1", sealed.payload, sealed.kemCiphertext) }
        fails { bjorn.box.open(astrid.verified, "c.2", sealed.payload, sealed.kemCiphertext) }
        fails { bjorn.box.open(cecilia.verified, "c.1", sealed.payload, sealed.kemCiphertext) }
        fails { bjorn.box.open(astrid.verified, "c.1", sealed.payload, "") }
    }
}
