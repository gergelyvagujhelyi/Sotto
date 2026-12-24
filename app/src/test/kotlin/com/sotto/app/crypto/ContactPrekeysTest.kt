package com.sotto.app.crypto

import com.sotto.app.data.local.dao.ContactDao
import com.sotto.app.data.local.entity.ContactEntity
import com.sotto.app.data.remote.ApiService
import com.sotto.app.data.remote.dto.KeyBundleDto
import com.sotto.app.data.remote.dto.PrekeysDto
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.Base64

/** What a dishonest relay can do with a contact's prekeys (docs/prekeys.md, "What the relay could try"). */
class ContactPrekeysTest {
    private val classical = AndroidClassicalKeyAgreement()
    private lateinit var pqc: BouncyCastlePqcProvider
    private val api = mockk<ApiService>()
    private val dao = mockk<ContactDao>(relaxed = true)
    private var contact: ContactEntity? = null
    private var bundle: KeyBundleDto? = null
    private lateinit var verifier: ContactKeyVerifier
    private lateinit var bob: Keys

    private fun b64(b: ByteArray) = Base64.getEncoder().encodeToString(b)

    private inner class Keys {
        val signing = classical.generateSigningKeyPair()
        val identity = classical.generateKeyAgreementKeyPair()
        val kem = pqc.generateKemKeyPair()
        val dsa = pqc.generateSigningKeyPair()
        val verified = VerifiedKeys("bob", identity.first, signing.first, kem.encapsulationKey, dsa.publicKey)

        fun sign(data: ByteArray): ByteArray = java.security.Signature.getInstance("Ed25519", "BC").run {
            initSign(java.security.KeyFactory.getInstance("Ed25519", "BC").generatePrivate(java.security.spec.PKCS8EncodedKeySpec(signing.second)))
            update(data)
            sign()
        }

        fun prekeys(created: Long): PrekeysDto {
            val x = classical.generateKeyAgreementKeyPair().first
            val k = pqc.generateKemKeyPair().encapsulationKey
            val payload = prekeyPayload("bob", verified.fingerprint, "0123456789abcdef", created, x, k)
            return PrekeysDto("0123456789abcdef", created, b64(x), b64(k), b64(sign(payload)), b64(pqc.sign(payload, dsa.privateKey)))
        }

        fun bundle(prekeys: PrekeysDto?, from: Keys? = null): KeyBundleDto {
            val plain = KeyBundleDto("bob", b64(signing.first), b64(identity.first), b64(kem.encapsulationKey), b64(dsa.publicKey), prekeys = prekeys)
            if (from == null) return plain
            val payload = KeyFingerprint.rotationPayload("bob", from.verified.fingerprint, verified.fingerprint)
            return plain.copy(
                rotationPrevFingerprint = from.verified.fingerprintHex,
                rotationSignature = b64(from.sign(payload)),
                rotationPqcSignature = b64(pqc.sign(payload, from.dsa.privateKey)),
            )
        }
    }

    @Before
    fun setUp() {
        installBouncyCastle()
        pqc = BouncyCastlePqcProvider()
        bob = Keys()
        coEvery { api.fetchKeyBundle(any(), any()) } answers { bundle }
        coEvery { dao.getByUserId(any()) } answers { contact }
        coEvery { dao.upsert(any()) } answers { contact = firstArg() }
        coEvery { dao.prekeysSeen(any(), any(), any()) } answers {
            contact = contact?.takeIf { it.keyFingerprint == secondArg<String>() }
                ?.let { it.copy(publishesPrekeys = true, prekeysCreated = maxOf(it.prekeysCreated, thirdArg())) } ?: contact
        }
        verifier = ContactKeyVerifier(api, dao, classical, pqc, mockk(relaxed = true))
        contact = bob.verified.toNewContact(verified = true)
    }

    private suspend fun known() = verifier.check("bob") as KeyCheck.Known

    private fun assertNoSession(keys: VerifiedKeys) = try {
        keys.toPeerKeys()
        fail("A session could start")
    } catch (_: IllegalStateException) {
    }

    @Test
    fun `prekeys are used and remembered`() = runTest {
        bundle = bob.bundle(bob.prekeys(1000))
        val result = known()
        assertEquals("0123456789abcdef", result.keys.toPeerKeys().prekeys!!.id)
        assertTrue(contact!!.publishesPrekeys)
        assertEquals(1000L, contact!!.prekeysCreated)
        assertEquals(contact, result.contact)
    }

    @Test
    fun `a contact that never had any starts without`() = runTest {
        bundle = bob.bundle(null)
        assertNull(known().keys.toPeerKeys().prekeys)
        assertFalse(contact!!.publishesPrekeys)
    }

    @Test
    fun `hidden, old and changed prekeys stop a new session, but not calls`() = runTest {
        bundle = bob.bundle(bob.prekeys(1000))
        known()
        val foreign = Keys().prekeys(2000)
        for (served in listOf(null, bob.prekeys(999), foreign, bob.prekeys(2000).copy(mlkemKey = foreign.mlkemKey))) {
            bundle = bob.bundle(served)
            val result = known() // the keys themselves are still good
            assertNoSession(result.keys)
            assertNull(result.keys.prekeys)
            assertEquals(1000L, contact!!.prekeysCreated)
        }
        bundle = bob.bundle(bob.prekeys(1000))
        known().keys.toPeerKeys()
    }

    @Test
    fun `changed prekeys of someone new stop a session too`() = runTest {
        contact = null
        bundle = bob.bundle(Keys().prekeys(1))
        assertNoSession((verifier.check("bob") as KeyCheck.Unknown).keys)
        bundle = bob.bundle(bob.prekeys(5))
        val keys = (verifier.check("bob") as KeyCheck.Unknown).keys
        assertEquals(5L, keys.toNewContact(verified = false).prekeysCreated)
        assertTrue(keys.toNewContact(verified = false).publishesPrekeys)
    }

    @Test
    fun `looking only for unchanged keys doesn't take up new ones, but knows the current prekeys`() = runTest {
        bundle = bob.bundle(bob.prekeys(1000))
        assertEquals(1000L, verifier.unchangedKeys("bob")!!.toPeerKeys().prekeys!!.createdMs)
        val before = contact
        val new = Keys()
        bundle = new.bundle(new.prekeys(2000), from = bob)
        assertNull(verifier.unchangedKeys("bob"))
        assertEquals(before, contact)
        assertTrue(known().rotated)
    }

    @Test
    fun `after a key change the dates start over, but prekeys stay required`() = runTest {
        bundle = bob.bundle(bob.prekeys(9_000_000)) // a thief dated it ahead
        known()
        val old = bob
        val new = Keys()

        bundle = new.bundle(null, from = old)
        val hidden = known()
        assertTrue(hidden.rotated)
        assertNoSession(hidden.keys)

        bundle = new.bundle(new.prekeys(1000), from = old)
        known().keys.toPeerKeys()
        assertEquals(1000L, contact!!.prekeysCreated)
        assertEquals(new.verified.fingerprintHex, contact!!.keyFingerprint)
        // Which keys led here, for groups whose list still has the old ones.
        assertTrue(contact!!.wasEndorsedBy(old.verified.fingerprintHex))
        assertFalse(contact!!.wasEndorsedBy(new.verified.fingerprintHex))
        val newer = Keys()
        bundle = newer.bundle(newer.prekeys(1000), from = new)
        known()
        assertTrue(contact!!.wasEndorsedBy(old.verified.fingerprintHex) && contact!!.wasEndorsedBy(new.verified.fingerprintHex))
    }

    @Test
    fun `a list with a contact's new keys that comes before this phone knew of them is right`() = runTest {
        val transport = mockk<com.sotto.app.data.repository.GroupTransport>(relaxed = true)
        val groupKeys = com.sotto.app.data.repository.GroupKeys(dao, api, verifier, mockk(relaxed = true), { transport })
        val new = Keys()
        coEvery { api.fetchKeyBundle(any(), any()) } throws IOException("offline")
        assertEquals(com.sotto.app.domain.model.GroupKeyState.PENDING, groupKeys.ensure("bob", new.verified.fingerprintHex, "Bob"))
        coEvery { api.fetchKeyBundle(any(), any()) } answers { bundle }
        // Keys their old ones didn't endorse: still a mismatch.
        bundle = new.bundle(null)
        assertEquals(com.sotto.app.domain.model.GroupKeyState.MISMATCH, groupKeys.ensure("bob", new.verified.fingerprintHex, "Bob"))
        bundle = new.bundle(null, from = bob)
        assertEquals(com.sotto.app.domain.model.GroupKeyState.OK, groupKeys.ensure("bob", new.verified.fingerprintHex, "Bob"))
        io.mockk.coVerify(exactly = 1) { transport.keysChanged("bob") }

        // The same for someone known only through groups: their other groups learn of it as well.
        val third = Keys()
        contact = contact!!.copy(groupOnly = true)
        bundle = third.bundle(null, from = new)
        assertEquals(com.sotto.app.domain.model.GroupKeyState.OK, groupKeys.ensure("bob", third.verified.fingerprintHex, "Bob"))
        assertTrue(contact!!.groupOnly && contact!!.wasEndorsedBy(new.verified.fingerprintHex))
        io.mockk.coVerify(exactly = 2) { transport.keysChanged("bob") }
    }

    @Test
    fun `keys from a share code get their prekeys only from a bundle with the same keys`() = runTest {
        contact = null
        val keys = bob.verified
        bundle = bob.bundle(bob.prekeys(7))
        assertTrue(verifier.fetchPrekeys(keys))
        assertEquals(7L, keys.toPeerKeys().prekeys!!.createdMs)

        val other = Keys()
        bundle = other.bundle(other.prekeys(8))
        assertFalse(verifier.fetchPrekeys(Keys().verified))
        bundle = null
        assertFalse(verifier.fetchPrekeys(keys))
        coEvery { api.fetchKeyBundle(any(), any()) } throws IOException("offline")
        assertFalse(verifier.fetchPrekeys(keys))
    }

    @Test
    fun `a group member's key change through the group keeps prekeys required`() = runTest {
        contact = bob.verified.toNewContact(verified = false).copy(groupOnly = true, publishesPrekeys = true, prekeysCreated = 9_000_000)
        val groupKeys = com.sotto.app.data.repository.GroupKeys(dao, api, verifier, mockk(relaxed = true), { mockk(relaxed = true) })
        val new = Keys()

        bundle = new.bundle(null)
        assertEquals(com.sotto.app.domain.model.GroupKeyState.OK, groupKeys.ensure("bob", new.verified.fingerprintHex, "Bob"))
        assertEquals(new.verified.fingerprintHex, contact!!.keyFingerprint)
        assertTrue(contact!!.publishesPrekeys)
        assertEquals("the dates start over", 0L, contact!!.prekeysCreated)
        assertNoSession(known().keys)

        bundle = new.bundle(new.prekeys(5))
        assertEquals("0123456789abcdef", known().keys.toPeerKeys().prekeys!!.id)
    }
}
