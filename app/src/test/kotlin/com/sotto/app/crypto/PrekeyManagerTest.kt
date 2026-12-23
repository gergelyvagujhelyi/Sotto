package com.sotto.app.crypto

import com.sotto.app.data.remote.ApiHttpException
import com.sotto.app.data.remote.ApiService
import com.sotto.app.data.remote.dto.KeyBundleDto
import com.sotto.app.data.remote.dto.PrekeysDto
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.Base64

/** Making, publishing, replacing and deleting our prekeys, against a relay with the real one's rules. */
class PrekeyManagerTest {
    private class AccountKeys(pqc: PqcProvider, classical: ClassicalKeyAgreement) {
        val signing = classical.generateSigningKeyPair()
        val identity = classical.generateKeyAgreementKeyPair()
        val kem = pqc.generateKemKeyPair()
        val dsa = pqc.generateSigningKeyPair()
        val verified = VerifiedKeys("me", identity.first, signing.first, kem.encapsulationKey, dsa.publicKey)
        fun sign(data: ByteArray): ByteArray = java.security.Signature.getInstance("Ed25519", "BC").run {
            initSign(java.security.KeyFactory.getInstance("Ed25519", "BC").generatePrivate(java.security.spec.PKCS8EncodedKeySpec(signing.second)))
            update(data)
            sign()
        }
    }

    private val classical = AndroidClassicalKeyAgreement()
    private lateinit var pqc: BouncyCastlePqcProvider
    private lateinit var keys: AccountKeys
    private val keyManager = mockk<KeyManager>(relaxed = true)
    private val api = mockk<ApiService>(relaxed = true)
    private var sets = listOf<OwnPrekeys>()
    private val secrets = mutableMapOf<String, PrekeySecrets>()
    private var staged = false
    private var foreign = false
    private var phoneTime = 1_800_000_000_000L
    private var relayTime = phoneTime

    /** The relay: what it holds, and what the next uploads run into. */
    private var held: PrekeysDto? = null
    private val uploads = mutableListOf<PrekeysDto>()
    private var before: () -> Unit = {}
    private var after: () -> Unit = {}
    private lateinit var manager: PrekeyManager

    @Before
    fun setUp() {
        installBouncyCastle()
        pqc = BouncyCastlePqcProvider()
        keys = AccountKeys(pqc, classical)
        every { keyManager.hasIdentity() } returns true
        every { keyManager.hasStagedKeys() } answers { staged }
        every { keyManager.getUserId() } returns "me"
        every { keyManager.publicIdentityKeys() } answers { keys.signing.first to keys.identity.first }
        every { keyManager.getPqcEncapsulationKey() } answers { keys.kem.encapsulationKey }
        every { keyManager.getMlDsaPublicKey() } answers { keys.dsa.publicKey }
        every { keyManager.getMlDsaPrivateKey() } answers { keys.dsa.privateKey.copyOf() }
        every { keyManager.sign(any()) } answers { keys.sign(firstArg()) }
        every { keyManager.getPrekeySets() } answers { sets }
        every { keyManager.storePrekeySets(any()) } answers { sets = firstArg() }
        every { keyManager.savePrekeySecrets(any(), any()) } answers {
            val s = secondArg<PrekeySecrets>()
            secrets[firstArg()] = PrekeySecrets(s.x25519Public.copyOf(), s.x25519Private.copyOf(), s.mlkemPublic.copyOf(), s.mlkemPrivate.copyOf())
        }
        every { keyManager.loadPrekeySecrets(any()) } answers {
            secrets[firstArg()]?.let { s -> PrekeySecrets(s.x25519Public.copyOf(), s.x25519Private.copyOf(), s.mlkemPublic.copyOf(), s.mlkemPrivate.copyOf()) }
        }
        every { keyManager.deletePrekeySecrets(any()) } answers { secrets.remove(firstArg<String>()); Unit }
        every { keyManager.setForeignPrekeysSeen(any()) } answers { foreign = firstArg() }
        coEvery { api.publishPrekeys(any()) } answers {
            before()
            val set = firstArg<PrekeysDto>()
            uploads += set
            val old = held
            if (PublicPrekeys.verify(set, keys.verified, classical, pqc) == null) throw ApiHttpException(400, "signature")
            if (set.createdMs > relayTime + DAY) throw ApiHttpException(400, "future")
            if (old != null && old != set && set.createdMs <= old.createdMs) throw ApiHttpException(409, "not newer")
            held = set
            after()
        }
        coEvery { api.fetchKeyBundle(any(), any()) } answers { KeyBundleDto("me", "", "", "", prekeys = held) }
        manager = PrekeyManager(keyManager, api, pqc, classical).also { it.now = { phoneTime } }
    }

    private fun days(n: Int) {
        phoneTime += n * DAY
        relayTime += n * DAY
    }

    private suspend fun failing(block: suspend () -> Unit) = try {
        block()
        fail("Should have thrown")
    } catch (_: Exception) {
    }

    @Test
    fun `a set is made once, signed by both keys, and its private halves fit`() = runTest {
        manager.refresh()
        val set = held!!
        assertNotNull(PublicPrekeys.verify(set, keys.verified, classical, pqc))
        val own = secrets.getValue(set.prekeyId)
        assertEquals(set.x25519Key, Base64.getEncoder().encodeToString(own.x25519Public))
        val sealed = pqc.encapsulate(Base64.getDecoder().decode(set.mlkemKey))
        assertTrue(sealed.sharedSecret.contentEquals(pqc.decapsulate(sealed.ciphertext, own.mlkemPrivate)))

        repeat(5) { manager.refresh() }
        assertEquals(1, uploads.size)
        assertTrue(sets.any { it.published })
    }

    @Test
    fun `it's replaced after a week, and the old private keys go 40 days after that`() = runTest {
        manager.refresh()
        val first = held!!.prekeyId
        days(6); manager.refresh()
        assertEquals(first, held!!.prekeyId)
        days(1); manager.refresh()
        assertNotEquals(first, held!!.prekeyId)
        days(40); manager.refresh()
        assertTrue(first in secrets)
        days(1); manager.refresh()
        assertFalse(first in secrets)
        assertEquals(sets.map { it.signed.prekeyId }.toSet(), secrets.keys)
    }

    @Test
    fun `a phone off for 90 days keeps the set others used meanwhile`() = runTest {
        manager.refresh()
        val first = held!!.prekeyId
        days(90); manager.refresh()
        assertNotEquals(first, held!!.prekeyId)
        assertTrue(first in secrets)
        days(39); manager.refresh()
        assertTrue(first in secrets)
    }

    @Test
    fun `a lost reply sends the same set again`() = runTest {
        after = { throw IOException("lost") }
        failing { manager.refresh() }
        assertFalse(sets.any { it.published })
        after = {}
        manager.refresh()
        assertEquals(1, uploads.toSet().size)
        assertTrue(sets.any { it.published })
        assertEquals(1, secrets.size)
    }

    @Test
    fun `without a connection the old set stays in use and isn't marked replaced`() = runTest {
        manager.refresh()
        val first = held!!.prekeyId
        days(8)
        before = { throw IOException("offline") }
        repeat(3) { failing { manager.refresh() } }
        assertNull(sets.first { it.signed.prekeyId == first }.replacedAt)
        assertEquals("one waiting set, not three", 2, sets.size)
        before = {}
        manager.refresh()
        assertNotNull(sets.first { it.signed.prekeyId == first }.replacedAt)
    }

    @Test
    fun `a set made with the clock far ahead is dropped once the clock is right`() = runTest {
        phoneTime += 365 * DAY
        before = { throw IOException("offline") }
        failing { manager.refresh() }
        phoneTime = relayTime
        before = {}
        manager.refresh()
        assertEquals(phoneTime, held!!.createdMs)
        assertEquals(1, secrets.size)
    }

    @Test
    fun `a clock moved back a little still gives a later date`() = runTest {
        phoneTime += DAY / 2
        manager.refresh()
        val first = held!!
        phoneTime -= DAY / 2
        days(7); phoneTime -= DAY / 2 // not due by this clock yet
        manager.refresh()
        days(1); manager.refresh()
        assertNotEquals(first.prekeyId, held!!.prekeyId)
        assertTrue(held!!.createdMs > first.createdMs)
    }

    /** A set made with our keys, but not by this phone. */
    private fun signedElsewhere(created: Long): PrekeysDto {
        val x = classical.generateKeyAgreementKeyPair().first
        val k = pqc.generateKemKeyPair().encapsulationKey
        val payload = prekeyPayload("me", keys.verified.fingerprint, "00000000000000ff", created, x, k)
        val b64 = Base64.getEncoder()
        return PrekeysDto(
            "00000000000000ff", created, b64.encodeToString(x), b64.encodeToString(k),
            b64.encodeToString(keys.sign(payload)), b64.encodeToString(pqc.sign(payload, keys.dsa.privateKey)),
        )
    }

    @Test
    fun `another one's set with an ordinary date is found the same day, long before ours is due`() = runTest {
        manager.refresh()
        days(2)
        held = signedElsewhere(relayTime)
        manager.refresh()
        assertTrue(foreign)
        assertTrue(held!!.prekeyId in secrets)
        assertEquals("the replaced one is kept for messages on their way", 2, secrets.size)
        foreign = false // put away by the user
        days(2); manager.refresh()
        assertFalse(foreign)
    }

    @Test
    fun `a set our keys didn't sign neither raises the alarm nor sets our next date`() = runTest {
        manager.refresh()
        val current = held!!
        held = signedElsewhere(phoneTime + 27_000 * DAY).copy(signature = Base64.getEncoder().encodeToString(ByteArray(64)))
        val junk = held!!
        days(1)
        coEvery { api.publishPrekeys(any()) } answers {
            uploads += firstArg<PrekeysDto>()
            throw ApiHttpException(409, "not newer")
        }
        manager.refresh()
        assertFalse(foreign)
        assertEquals(phoneTime, uploads.last().createdMs)
        assertTrue("others may have used it", current.prekeyId in secrets)
        assertEquals(junk, held)
    }

    @Test
    fun `an old set of ours handed out again raises no alarm`() = runTest {
        manager.refresh()
        val first = held!!
        days(7); manager.refresh()
        days(41); manager.refresh()
        assertFalse(first.prekeyId in secrets)
        val current = held!!
        held = first
        days(1); manager.refresh()
        assertFalse(foreign)
        assertEquals(current, held)
    }

    @Test
    fun `a set the relay lost goes to it again`() = runTest {
        manager.refresh()
        val current = held!!
        held = null
        manager.refresh()
        assertNull("looked at a moment ago", held)
        days(1); manager.refresh()
        assertEquals(current, held)
    }

    @Test
    fun `a set the relay lost is tried again at once if sending it failed`() = runTest {
        manager.refresh()
        val current = held!!
        days(1)
        held = null
        before = { throw IOException("offline") }
        failing { manager.refresh() }
        before = {}
        manager.refresh()
        assertEquals(current, held)
    }

    @Test
    fun `a set that may have been handed out is kept when a later one took its place`() = runTest {
        after = { throw IOException("lost") }
        failing { manager.refresh() }
        after = {}
        val first = held!!.prekeyId
        days(1)
        held = signedElsewhere(relayTime)
        manager.refresh()
        assertTrue(foreign)
        assertTrue(first in secrets)
        assertTrue(held!!.prekeyId in secrets)
        assertNotEquals(first, held!!.prekeyId)
        days(39); manager.refresh()
        assertTrue(first in secrets)
        days(2); manager.refresh()
        assertFalse(first in secrets)
    }

    @Test
    fun `the set a key change brought is kept even if the relay then refuses it`() = runTest {
        val sent = manager.makeForNewKeys("me", keys.verified.fingerprint, keys::sign) { pqc.sign(it, keys.dsa.privateKey) }
        phoneTime += 1000
        held = signedElsewhere(phoneTime)
        manager.refresh()
        assertTrue(sent.prekeyId in secrets)
        assertNotEquals(sent.prekeyId, held!!.prekeyId)
        assertTrue(held!!.prekeyId in secrets)
    }

    @Test
    fun `private keys that can't be read for a moment aren't deleted`() = runTest {
        after = { throw IOException("lost") }
        failing { manager.refresh() }
        after = {}
        val first = held!!.prekeyId
        every { keyManager.loadPrekeySecrets(first) } throws java.security.GeneralSecurityException("Keystore")
        days(1); manager.refresh()
        assertTrue(first in secrets)
        assertNotEquals("a readable one takes over", first, held!!.prekeyId)
        assertEquals("its 40 days start when it's replaced", phoneTime, sets.first { it.signed.prekeyId == first }.replacedAt)
        assertFalse(foreign)
    }

    @Test
    fun `a published set whose keys can't be read is replaced at the next run, not after its week`() = runTest {
        manager.refresh()
        val first = held!!.prekeyId
        every { keyManager.loadPrekeySecrets(first) } returns null
        manager.refresh()
        assertNotEquals(first, held!!.prekeyId)
        assertEquals(2, uploads.size)
        manager.refresh()
        assertEquals(2, uploads.size)
    }

    @Test
    fun `unreadable keys of a set still handed out are kept through weeks offline`() = runTest {
        after = { throw IOException("lost") }
        failing { manager.refresh() }
        after = {}
        val first = held!!.prekeyId
        every { keyManager.loadPrekeySecrets(first) } throws java.security.GeneralSecurityException("Keystore")
        before = { throw IOException("offline") }
        failing { manager.refresh() }
        days(41)
        before = {}
        manager.refresh()
        assertNotEquals(first, held!!.prekeyId)
        assertTrue(first in secrets)
    }

    @Test
    fun `a wrong date on the phone deletes no private keys`() = runTest {
        manager.refresh()
        val first = held!!.prekeyId
        days(7); manager.refresh()
        phoneTime += 60 * DAY
        before = { throw ApiHttpException(401, "clock") }
        repeat(2) { failing { manager.refresh() } }
        assertTrue(first in secrets)
        phoneTime -= 60 * DAY
        before = {}
        manager.refresh()
        assertTrue(first in secrets)
        assertTrue(held!!.prekeyId in secrets)
        assertFalse(foreign)
    }

    @Test
    fun `a later set someone else published is replaced and noted`() = runTest {
        manager.refresh()
        days(8)
        val created = relayTime + DAY / 2
        held = signedElsewhere(created)
        assertFalse(foreign)
        manager.refresh()
        assertTrue(foreign)
        assertEquals(created + 1, held!!.createdMs)
        assertTrue(held!!.prekeyId in secrets)
    }

    @Test
    fun `an older relay without prekeys leaves one set waiting`() = runTest {
        before = { throw ApiHttpException(404, "not found") }
        repeat(3) { manager.refresh() }
        assertEquals(1, sets.size)
        assertFalse(sets.any { it.published })
        before = {}
        manager.refresh()
        assertTrue(sets.any { it.published })
    }

    @Test
    fun `a key change brings its own set, and the old keys' sets go`() = runTest {
        manager.refresh()
        val old = held!!.prekeyId
        val next = AccountKeys(pqc, classical)
        staged = true
        val sent = manager.makeForNewKeys("me", next.verified.fingerprint, next::sign) { pqc.sign(it, next.dsa.privateKey) }
        manager.refresh() // nothing while it's unsettled
        assertEquals(1, uploads.size)
        assertTrue(old in secrets)

        // The relay took it, with the new keys; the phone promoted them.
        held = sent
        keys = next
        staged = false
        manager.refresh()
        assertEquals(sent, held)
        assertTrue(sets.any { it.published })
        assertEquals(setOf(sent.prekeyId), secrets.keys)
    }

    @Test
    fun `a key change that failed leaves the current set as it was`() = runTest {
        manager.refresh()
        val current = held!!
        val next = AccountKeys(pqc, classical)
        staged = true
        manager.makeForNewKeys("me", next.verified.fingerprint, next::sign) { pqc.sign(it, next.dsa.privateKey) }
        staged = false
        manager.refresh()
        assertEquals(setOf(current.prekeyId), secrets.keys)
        assertEquals(current, held)
        assertEquals(1, uploads.size)
    }

    @Test
    fun `a stop at any step is picked up by the next run`() = runTest {
        // Listed, but its private keys never got stored.
        every { keyManager.savePrekeySecrets(any(), any()) } throws IOException("full")
        failing { manager.refresh() }
        assertTrue(uploads.isEmpty())
        every { keyManager.savePrekeySecrets(any(), any()) } answers {
            val s = secondArg<PrekeySecrets>()
            secrets[firstArg()] = PrekeySecrets(s.x25519Public.copyOf(), s.x25519Private.copyOf(), s.mlkemPublic.copyOf(), s.mlkemPrivate.copyOf())
        }
        manager.refresh()
        assertEquals(1, sets.size)
        assertTrue(held!!.prekeyId in secrets)
    }

    private companion object {
        const val DAY = 24L * 60 * 60 * 1000
    }
}
