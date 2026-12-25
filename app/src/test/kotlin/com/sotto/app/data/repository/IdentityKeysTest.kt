package com.sotto.app.data.repository

import com.sotto.app.crypto.KeyFingerprint
import com.sotto.app.crypto.KeyManager
import com.sotto.app.data.remote.ApiService
import com.sotto.app.data.remote.dto.ResolveShareCodeResponse
import com.sotto.app.domain.repository.KeyPair
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import org.junit.After
import org.junit.Before
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Base64

/** Our private keys don't outlive their use, and contacts are only added with keys matching their share code. */
class IdentityKeysTest {
    private val keyManager = mockk<KeyManager>(relaxed = true)
    private val apiService = mockk<ApiService>(relaxed = true)
    private val contactDao = mockk<com.sotto.app.data.local.dao.ContactDao>(relaxed = true)
    private val cryptoEngine = mockk<com.sotto.app.domain.repository.CryptoEngine>(relaxed = true)
    private val pqcProvider = mockk<com.sotto.app.crypto.PqcProvider>(relaxed = true)
    private val resets = mockk<com.sotto.app.crypto.SessionResetSender>(relaxed = true)
    private val keyVerifier = mockk<com.sotto.app.crypto.ContactKeyVerifier>(relaxed = true)
    private val prekeyManager = mockk<com.sotto.app.crypto.PrekeyManager>(relaxed = true)
    private val push = mockk<com.sotto.app.domain.repository.PushTokenRepository>(relaxed = true)
    private val groups = mockk<GroupRepositoryImpl>(relaxed = true)
    private val repo = IdentityRepositoryImpl(
        cryptoEngine = cryptoEngine,
        pqcProvider = pqcProvider,
        keyManager = keyManager,
        apiService = apiService,
        contactDao = contactDao,
        conversationDao = mockk(relaxed = true),
        messageDao = mockk(relaxed = true),
        sessionResetSender = resets,
        keyVerifier = keyVerifier,
        contactNames = mockk(relaxed = true),
        prekeyManager = prekeyManager,
        pushTokenRepository = push,
        groups = { groups },
    )

    @Before
    fun setUp() {
        mockkStatic(android.util.Base64::class, android.util.Log::class)
        every { android.util.Base64.encodeToString(any(), any()) } answers { Base64.getEncoder().encodeToString(firstArg()) }
        every { android.util.Log.e(any(), any()) } returns 0
    }

    @After
    fun tearDown() = unmockkAll()

    private fun stubIdentity(loaded: KeyPair) {
        every { keyManager.loadIdentityKeyPair() } returns loaded
        every { keyManager.getCreatedAt() } returns 1L
        every { keyManager.getPqcEncapsulationKey() } returns ByteArray(1184) { 5 }
        every { keyManager.getMlDsaPublicKey() } returns ByteArray(1952) { 6 }
    }

    private fun KeyPair.privateKeysWiped() =
        privateSigningKey.all { it == 0.toByte() } && privateIdentityKey.all { it == 0.toByte() }

    @Test
    fun `getIdentity wipes the private keys it loads`() = runTest {
        val loaded = KeyPair(ByteArray(32) { 1 }, ByteArray(48) { 2 }, ByteArray(32) { 3 }, ByteArray(32) { 4 })
        stubIdentity(loaded)
        every { keyManager.getUserId() } returns "me"

        val identity = repo.getIdentity()

        assertEquals("me", identity!!.userId)
        assertTrue(identity.publicSigningKey.all { it == 1.toByte() })
        assertTrue(loaded.privateKeysWiped())
    }

    @Test
    fun `signing up again with keys left from an unfinished sign-up wipes their private keys`() = runTest {
        val loaded = KeyPair(ByteArray(32) { 1 }, ByteArray(48) { 2 }, ByteArray(32) { 3 }, ByteArray(32) { 4 })
        stubIdentity(loaded)
        every { keyManager.getUserId() } returns null // no account yet
        coEvery { apiService.bootstrapIdentity(any()) } returns
            com.sotto.app.data.remote.dto.BootstrapResponse(userId = "me", shareCode = "x")

        repo.getOrCreateIdentity("invite")

        assertTrue(loaded.privateKeysWiped())
    }

    @Test
    fun `an account without post-quantum keys can't be added`() = runTest {
        val enc = Base64.getEncoder()
        every { keyManager.getUserId() } returns "me"
        coEvery { apiService.resolveShareCode("code") } returns ResolveShareCodeResponse(
            userId = "old", publicSigningKey = enc.encodeToString(ByteArray(32) { 2 }),
            publicIdentityKey = enc.encodeToString(ByteArray(32) { 1 }), pqcEncapsulationKey = "",
        )
        try {
            repo.addContact("code")
            fail("an account without post-quantum keys was added")
        } catch (e: com.sotto.app.domain.repository.NoPostQuantumKeysException) {
            assertEquals("old", e.userId)
        }
        coVerify(exactly = 0) { contactDao.upsert(any()) }
    }

    @Test
    fun `keys that don't match the share code are refused`() = runTest {
        val enc = Base64.getEncoder()
        val realId = ByteArray(32) { 1 }; val realSign = ByteArray(32) { 2 }
        val realKem = ByteArray(1184) { 5 }; val realMlDsa = ByteArray(1952) { 6 }
        val code = KeyFingerprint.shareCode(KeyFingerprint.compute(realId, realSign, realKem, realMlDsa))
        assertEquals(16, code.length) // 12 bytes, base64url

        every { keyManager.getUserId() } returns "me"
        coEvery { apiService.resolveShareCode(code) } returns ResolveShareCodeResponse(
            userId = "peer", publicSigningKey = enc.encodeToString(ByteArray(32) { 9 }),
            publicIdentityKey = enc.encodeToString(realId), pqcEncapsulationKey = enc.encodeToString(realKem),
            pqcSigningKey = enc.encodeToString(realMlDsa),
        )
        try {
            repo.addContact(code)
            fail("substituted keys must be refused")
        } catch (e: SecurityException) {
            assertTrue(e.message!!.contains("do not match"))
        }
        coVerify(exactly = 0) { contactDao.upsert(any()) }
    }

    @Test
    fun `after a crash mid-rotation, a relay that refuses the old keys is asked with the staged ones`() = runTest {
        val staged = ByteArray(32) { 7 }
        every { android.util.Base64.decode(any<String>(), any()) } answers { Base64.getDecoder().decode(firstArg<String>()) }
        every { android.util.Log.w(any(), any<String>()) } returns 0
        every { android.util.Log.w(any(), any<String>(), any()) } returns 0
        every { android.util.Log.i(any(), any()) } returns 0
        every { android.util.Log.d(any(), any()) } returns 0
        every { keyManager.hasStagedKeys() } returns true
        every { keyManager.isRotationConfirmedByServer() } returns false
        every { keyManager.getStagedPublicSigningKey() } returns staged
        every { keyManager.getUserId() } returns "me"
        // Signed in with the old keys: the relay already holds the new ones and refuses (401).
        coEvery { apiService.fetchKeyBundle("me", false) } throws com.sotto.app.data.remote.ApiHttpException(401, "no")
        coEvery { apiService.fetchKeyBundle("me", true) } returns com.sotto.app.data.remote.dto.KeyBundleDto(
            userId = "me",
            publicSigningKey = Base64.getEncoder().encodeToString(staged),
            publicIdentityKey = "",
            pqcEncapsulationKey = "",
        )

        repo.resolvePendingRotation()

        coVerify { apiService.fetchKeyBundle("me", true) }
        io.mockk.verify { keyManager.markRotationConfirmedByServer() }
    }

    private lateinit var newPair: KeyPair

    /** A key change up to the point where the new prekeys are made. */
    private fun stubRotation(): () -> Boolean {
        com.sotto.app.crypto.installBouncyCastle()
        val signing = com.sotto.app.crypto.AndroidClassicalKeyAgreement().generateSigningKeyPair()
        var staged = false
        stubIdentity(KeyPair(ByteArray(32) { 1 }, ByteArray(48) { 2 }, ByteArray(32) { 3 }, ByteArray(32) { 4 }))
        every { keyManager.getUserId() } returns "me"
        every { keyManager.getMlDsaPrivateKey() } answers { ByteArray(8) }
        every { keyManager.sign(any()) } returns ByteArray(64)
        every { keyManager.hasStagedKeys() } answers { staged }
        every { keyManager.stageIdentityKeyPair(any()) } answers { staged = true }
        every { keyManager.clearStagedKeys() } answers { staged = false }
        every { keyManager.promoteStagedKeys() } answers { staged = false }
        newPair = KeyPair(signing.first, signing.second, ByteArray(32) { 8 }, ByteArray(32) { 9 })
        coEvery { cryptoEngine.generateIdentity() } returns newPair
        val pqc = com.sotto.app.crypto.BouncyCastlePqcProvider()
        every { pqcProvider.generateKemKeyPair() } returns pqc.generateKemKeyPair()
        every { pqcProvider.generateSigningKeyPair() } returns pqc.generateSigningKeyPair()
        every { pqcProvider.sign(any(), any()) } returns ByteArray(8)
        coEvery { contactDao.getAllWithKeys() } returns listOf(mockk(relaxed = true) { every { userId } returns "peer" })
        return { staged }
    }

    @Test
    fun `contacts hear of new keys while the renewal still hangs`() = runTest {
        stubRotation()
        val hang = kotlinx.coroutines.CompletableDeferred<Unit>()
        coEvery { prekeyManager.refresh() } coAnswers { hang.await() }
        var told = false
        coEvery { resets.send("peer", any(), any()) } coAnswers { told = true }
        coEvery { push.installationId() } returns "this-phone"
        val change = launch { repo.rotateIdentityKeys() }
        testScheduler.runCurrent()
        coVerify { apiService.rotateKeys(match { it.fid == "this-phone" && it.prekeys != null }) }
        assertTrue(told)
        assertTrue("the renewal is still waited for", change.isActive)
        assertTrue(newPair.privateKeysWiped())
        hang.complete(Unit)
        change.join()
    }

    @Test
    fun `sessions with the old keys go before the key change is over, so a stop in between can't keep them`() = runTest {
        val staged = stubRotation()
        val stagedAtClear = mutableListOf<Boolean>()
        coEvery { cryptoEngine.clearAllSessions() } coAnswers { stagedAtClear += staged() }
        repo.rotateIdentityKeys()
        assertEquals(listOf(true, false), stagedAtClear)
    }

    @Test
    fun `new keys the relay has are taken into use even if the old sessions can't be cleared first`() = runTest {
        val staged = stubRotation()
        var calls = 0
        coEvery { cryptoEngine.clearAllSessions() } coAnswers { if (calls++ == 0) throw IllegalStateException("unreadable") }
        io.mockk.mockkStatic(android.util.Log::class)
        try {
            every { android.util.Log.w(any<String>(), any<String>()) } returns 0
            every { android.util.Log.e(any<String>(), any<String>()) } returns 0
            repo.rotateIdentityKeys()
        } finally {
            io.mockk.unmockkStatic(android.util.Log::class)
        }
        assertTrue(!staged())
        assertEquals(2, calls)
    }

    @Test
    fun `a key change goes on when the screen is left while it waits`() = runTest {
        val staged = stubRotation()
        val wait = kotlinx.coroutines.CompletableDeferred<Unit>()
        coEvery { prekeyManager.makeForNewKeys(any(), any(), any(), any()) } coAnswers { wait.await(); mockk(relaxed = true) }
        val change = launch { repo.rotateIdentityKeys() }
        testScheduler.runCurrent()
        assertTrue(staged())
        change.cancel()
        wait.complete(Unit)
        change.join()
        coVerify(exactly = 1) { apiService.rotateKeys(any()) }
        assertEquals(false, staged())
    }

    @Test
    fun `a key change that fails before it's sent leaves nothing staged`() = runTest {
        val staged = stubRotation()
        coEvery { prekeyManager.makeForNewKeys(any(), any(), any(), any()) } throws java.io.IOException("full")
        try {
            repo.rotateIdentityKeys()
            fail("Should have thrown")
        } catch (_: java.io.IOException) {
        }
        assertEquals(false, staged())
        coVerify(exactly = 0) { apiService.rotateKeys(any()) }
    }

    @Test
    fun `a name that arrives while someone is being added stays`() = runTest {
        val enc = Base64.getEncoder()
        val keys = com.sotto.app.crypto.VerifiedKeys("peer", ByteArray(32) { 1 }, ByteArray(32) { 2 }, ByteArray(1184) { 5 }, ByteArray(1952) { 6 })
        every { keyManager.getUserId() } returns "me"
        coEvery { apiService.resolveShareCode(keys.shareCode) } returns ResolveShareCodeResponse(
            userId = "peer", publicSigningKey = enc.encodeToString(keys.publicSigningKey),
            publicIdentityKey = enc.encodeToString(keys.publicIdentityKey), pqcEncapsulationKey = enc.encodeToString(keys.pqcEncapsulationKey),
            pqcSigningKey = enc.encodeToString(keys.pqcSigningKey),
        )
        var row: com.sotto.app.data.local.entity.ContactEntity? = null
        coEvery { contactDao.getByUserId("peer") } answers { row }
        coEvery { contactDao.upsert(any()) } answers { row = firstArg() }
        coEvery { cryptoEngine.ensureSession(any()) } returns com.sotto.app.domain.repository.SessionInfo(true)
        coEvery { keyVerifier.fetchPrekeys(any()) } answers {
            // Their first message comes in while we wait for the relay.
            row = keys.toNewContact(verified = false).copy(displayName = "Freja", profileName = "Freja", groupOnly = true)
            true
        }
        repo.addContact(keys.shareCode)
        assertEquals("Freja", row!!.displayName)
        assertEquals("Freja", row!!.profileName)
        assertTrue(row!!.verified)
        assertTrue(row!!.pqcEstablished)
        assertEquals(false, row!!.groupOnly)
        // A group of ours that lists other keys for them takes these.
        coVerify(exactly = 1) { groups.keysRotated("peer") }

        // Someone removed before, whose prekeys the relay doesn't send now: added all the same, without a session yet.
        row = null
        coEvery { keyVerifier.fetchPrekeys(any()) } returns true
        coEvery { cryptoEngine.ensureSession(any()) } throws com.sotto.app.domain.repository.PrekeysMissingException("peer")
        repo.addContact(keys.shareCode)
        assertTrue(row!!.verified)
        assertEquals(false, row!!.pqcEstablished)
    }

    @Test
    fun `groups hear of the account's new keys, also when the change is settled at the next start`() = runTest {
        stubRotation()
        repo.rotateIdentityKeys()
        coVerify(exactly = 1) { groups.ownKeysChanged() }
        every { keyManager.hasStagedKeys() } returns true
        every { keyManager.isRotationConfirmedByServer() } returns true
        repo.resolvePendingRotation()
        coVerify(exactly = 2) { groups.ownKeysChanged() }
    }

    @Test
    fun `the push ID is registered once more after a key change, also when its answer was lost`() = runTest {
        stubRotation()
        coEvery { push.installationId() } returns "this-phone"
        repo.rotateIdentityKeys()
        coVerify(exactly = 1) { push.registerAgain() }

        // Settled at the next start: the relay had taken it.
        every { keyManager.hasStagedKeys() } returns true
        every { keyManager.isRotationConfirmedByServer() } returns true
        repo.resolvePendingRotation()
        coVerify(exactly = 2) { push.registerAgain() }
    }
}
