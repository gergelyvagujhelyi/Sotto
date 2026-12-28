package com.sotto.app.crypto

import com.sotto.app.data.local.dao.ContactDao
import com.sotto.app.data.local.entity.ContactEntity
import com.sotto.app.data.remote.ApiService
import com.sotto.app.data.remote.dto.KeyBundleDto
import com.sotto.app.data.remote.dto.PrekeysDto
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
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
    private val crypto = mockk<com.sotto.app.domain.repository.CryptoEngine>(relaxed = true)
    private val messages = mockk<com.sotto.app.domain.repository.MessageRepository>(relaxed = true)
    private val keyManager = mockk<KeyManager>(relaxed = true)
    private var underWay = listOf<KeyChange>()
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
        coEvery { dao.takeUpKeys(any(), any(), any(), any(), any(), any(), any()) } answers { takeUp(args) }
        coEvery { dao.prekeysSeen(any(), any(), any()) } answers {
            contact = contact?.takeIf { it.keyFingerprint == secondArg<String>() }
                ?.let { it.copy(publishesPrekeys = true, prekeysCreated = maxOf(it.prekeysCreated, thirdArg())) } ?: contact
        }
        coEvery { dao.rememberEncapsulationKey(any(), any(), any()) } answers {
            contact = contact?.takeIf { it.keyFingerprint == secondArg<String>() }?.copy(pqcEncapsulationKey = thirdArg()) ?: contact
        }
        every { keyManager.getKeyChangesUnderWay() } answers { underWay }
        every { keyManager.beginKeyChange(any()) } answers { underWay = underWay + firstArg<KeyChange>() }
        every { keyManager.endKeyChange(any()) } answers { underWay = underWay.filter { it.userId != firstArg<String>() } }
        verifier = ContactKeyVerifier(api, dao, classical, pqc, crypto, { messages }, keyManager)
        contact = bob.verified.toNewContact(verified = true)
    }

    /** As TAKE_UP_KEYS (TakeUpKeysSqlTest). */
    private fun takeUp(a: List<Any?>): Int {
        contact = contact?.takeIf { it.keyFingerprint == a[1] }?.copy(
            publicIdentityKey = a[2] as ByteArray, publicSigningKey = a[3] as ByteArray, pqcSigningKey = a[4] as ByteArray,
            keyFingerprint = a[5] as String, endorsedBy = a[6] as String, prekeysCreated = 0,
        ) ?: return 0
        return 1
    }

    @Test
    fun `stored keys serve without a lookup, but only those that are pinned`() = runTest {
        // Stored by a version that didn't keep the ML-KEM key: a lookup fills it in.
        contact = contact!!.copy(pqcEncapsulationKey = null)
        assertNull(verifier.storedKeys("bob"))
        bundle = bob.bundle(null)
        known()
        bundle = null
        assertEquals(bob.verified.fingerprintHex, verifier.storedKeys("bob")!!.fingerprintHex)

        // Their keys were replaced, and the stored one is still the old: it doesn't go with the pinned ones.
        contact = Keys().verified.toNewContact(verified = true).copy(pqcEncapsulationKey = bob.kem.encapsulationKey)
        assertNull(verifier.storedKeys("bob"))
    }

    @Test
    fun `new keys leave alone what changed meanwhile`() = runTest {
        val old = bob
        val new = Keys()
        bundle = new.bundle(new.prekeys(1000), from = old)
        contact = contact!!.copy(groupOnly = true)
        coEvery { crypto.moveToEndorsedKeys(any(), any(), any()) } answers { contact = contact!!.copy(nickname = "Bosse", groupOnly = false) }
        val result = known()
        assertTrue(result.rotated)
        assertEquals("Bosse", contact!!.nickname)
        assertFalse(contact!!.groupOnly)
        assertEquals(new.verified.fingerprintHex, contact!!.keyFingerprint)
        assertEquals(contact, result.contact)

        // Removed: not brought back, and no line about them.
        bundle = Keys().bundle(null, from = new)
        coEvery { crypto.moveToEndorsedKeys(any(), any(), any()) } answers { contact = null }
        assertEquals(KeyCheck.Unavailable, verifier.check("bob"))
        assertNull(contact)
        io.mockk.coVerify(exactly = 1) { messages.keysChanged("bob", any()) }
    }

    @Test
    fun `new keys whose note the app was stopped before get it at the next start, once`() = runTest {
        class Stopped : Error()
        suspend fun stopped() = try {
            verifier.check("bob")
            fail("The app should have stopped")
        } catch (_: Stopped) {
        }
        val new = Keys()
        bundle = new.bundle(null, from = bob)

        // Before the new keys were stored: nothing to note, and the next check takes them up.
        coEvery { dao.takeUpKeys(any(), any(), any(), any(), any(), any(), any()) } throws Stopped()
        stopped()
        verifier.finishKeyChanges()
        io.mockk.coVerify(exactly = 0) { messages.keysChanged(any(), any()) }
        assertTrue(underWay.isEmpty())

        // Right after: no check sees the change any more.
        coEvery { dao.takeUpKeys(any(), any(), any(), any(), any(), any(), any()) } answers { takeUp(args); throw Stopped() }
        stopped()
        val at = underWay.single().at
        assertFalse(known().rotated)
        io.mockk.coVerify(exactly = 0) { messages.keysChanged(any(), any()) }
        verifier.finishKeyChanges()
        verifier.finishKeyChanges()
        io.mockk.coVerify(exactly = 1) { messages.keysChanged("bob", at) }

        // While it was being noted: again with the same time, which makes it the same line.
        coEvery { dao.takeUpKeys(any(), any(), any(), any(), any(), any(), any()) } answers { takeUp(args) }
        val second = Keys()
        bundle = second.bundle(null, from = new)
        val times = mutableListOf<Long>()
        coEvery { messages.keysChanged(any(), capture(times)) } throws Stopped()
        stopped()
        coEvery { messages.keysChanged(any(), capture(times)) } returns Unit
        verifier.finishKeyChanges()
        assertEquals(2, times.size)
        assertEquals(1, times.toSet().size)
        assertTrue(underWay.isEmpty())

        // Newer keys before the older ones were noted: each has its line.
        val stored = contact!!.keyFingerprint!!
        underWay = listOf(KeyChange("bob", stored, 1))
        val newest = Keys()
        bundle = newest.bundle(null, from = second)
        assertTrue(known().rotated)
        assertEquals(4, times.size)
        assertEquals(1L, times[2])
        assertTrue(underWay.isEmpty())

        // They couldn't be stored: nothing is left to note.
        bundle = Keys().bundle(null, from = newest)
        coEvery { dao.takeUpKeys(any(), any(), any(), any(), any(), any(), any()) } throws IOException("full")
        try {
            known()
            fail("The failure should come through")
        } catch (_: IOException) {
        }
        assertTrue(underWay.isEmpty())

        // Removed meanwhile: forgotten.
        underWay = listOf(KeyChange("bob", contact!!.keyFingerprint!!, 1))
        contact = null
        verifier.finishKeyChanges()
        assertEquals(4, times.size)
        assertTrue(underWay.isEmpty())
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
    fun `of several lookups at once, one says the keys changed and all have the new ones`() = runTest {
        val old = bob
        val new = Keys()
        bundle = new.bundle(new.prekeys(1000), from = old)
        coEvery { dao.takeUpKeys(any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            kotlinx.coroutines.delay(10)
            takeUp(args)
        }
        val results = List(5) { async { known() } }.awaitAll()
        assertEquals(1, results.count { it.rotated })
        assertTrue(results.all { it.contact.keyFingerprint == new.verified.fingerprintHex })
        assertFalse(known().rotated)
        io.mockk.coVerify(exactly = 1) { messages.keysChanged("bob", any()) }
    }

    @Test
    fun `an answer from before the change, compared after it, isn't taken for wrong keys`() = runTest {
        val old = bob
        val new = Keys()
        val changed = new.bundle(new.prekeys(1000), from = old)
        val slow = kotlinx.coroutines.CompletableDeferred<KeyBundleDto?>()
        var asked = 0
        coEvery { api.fetchKeyBundle(any(), any()) } coAnswers { if (asked++ == 0) slow.await() else changed }
        val first = async { verifier.check("bob") }
        testScheduler.runCurrent()
        assertTrue(known().rotated)
        slow.complete(old.bundle(old.prekeys(1000)))
        assertEquals(new.verified.fingerprintHex, (first.await() as KeyCheck.Known).contact.keyFingerprint)

        // Keys nobody endorsed stay refused, and are asked for once.
        asked = 1
        coEvery { api.fetchKeyBundle(any(), any()) } answers { asked++; Keys().bundle(null) }
        assertTrue(verifier.check("bob") is KeyCheck.Mismatch)
        assertEquals(2, asked)

        // Also if the contact is removed meanwhile: the relay's keys aren't taken as someone new's.
        var reads = 0
        val stored = contact
        for (gone in 3..5) {
            reads = 0
            coEvery { dao.getByUserId(any()) } answers { stored.takeIf { ++reads < gone }?.let { if (reads == 1) it.copy(keyFingerprint = "older") else it } }
            assertTrue("gone at read $gone", verifier.check("bob") is KeyCheck.Mismatch)
        }
    }

    @Test
    fun `new keys are noted also when whoever asked is gone, or a first try failed`() = runTest {
        val old = bob
        val new = Keys()
        bundle = new.bundle(new.prekeys(1000), from = old)
        val stored = kotlinx.coroutines.CompletableDeferred<Unit>()
        coEvery { dao.takeUpKeys(any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            takeUp(args).also {
                stored.complete(Unit)
                kotlinx.coroutines.delay(10)
            }
        }
        val asking = launch { known() }
        stored.await()
        asking.cancel()
        asking.join()
        io.mockk.coVerify(exactly = 1) { crypto.moveToEndorsedKeys("bob", any(), any()) }
        io.mockk.coVerify(exactly = 1) { messages.keysChanged("bob", any()) }

        bundle = Keys().bundle(null, from = new)
        coEvery { crypto.moveToEndorsedKeys("bob", any(), any()) } throws IOException("full")
        try {
            known()
            fail("The failure should come through")
        } catch (_: IOException) {
        }
        assertEquals(new.verified.fingerprintHex, contact!!.keyFingerprint)
        io.mockk.coVerify(exactly = 1) { messages.keysChanged("bob", any()) }
        coEvery { crypto.moveToEndorsedKeys("bob", any(), any()) } returns Unit
        assertTrue(known().rotated)
        io.mockk.coVerify(exactly = 2) { messages.keysChanged("bob", any()) }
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
        val groupKeys = com.sotto.app.data.repository.GroupKeys(dao, api, verifier, mockk(relaxed = true))
        val new = Keys()
        coEvery { api.fetchKeyBundle(any(), any()) } throws IOException("offline")
        assertEquals(com.sotto.app.domain.model.GroupKeyState.PENDING, groupKeys.ensure("bob", new.verified.fingerprintHex, "Bob"))
        coEvery { api.fetchKeyBundle(any(), any()) } answers { bundle }
        // Keys their old ones didn't endorse: still a mismatch.
        bundle = new.bundle(null)
        assertEquals(com.sotto.app.domain.model.GroupKeyState.MISMATCH, groupKeys.ensure("bob", new.verified.fingerprintHex, "Bob"))
        bundle = new.bundle(null, from = bob)
        assertEquals(com.sotto.app.domain.model.GroupKeyState.OK, groupKeys.ensure("bob", new.verified.fingerprintHex, "Bob"))
        io.mockk.coVerify(exactly = 1) { messages.keysChanged("bob", any()) }

        // The same for someone known only through groups: their other groups learn of it as well.
        val third = Keys()
        contact = contact!!.copy(groupOnly = true)
        bundle = third.bundle(null, from = new)
        assertEquals(com.sotto.app.domain.model.GroupKeyState.OK, groupKeys.ensure("bob", third.verified.fingerprintHex, "Bob"))
        assertTrue(contact!!.groupOnly && contact!!.wasEndorsedBy(new.verified.fingerprintHex))
        io.mockk.coVerify(exactly = 2) { messages.keysChanged("bob", any()) }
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
        val groupKeys = com.sotto.app.data.repository.GroupKeys(dao, api, verifier, mockk(relaxed = true))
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
