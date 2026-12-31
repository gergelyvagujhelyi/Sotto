package com.sotto.app.data.repository

import android.content.Context
import com.sotto.app.R
import com.sotto.app.crypto.ContactKeyVerifier
import com.sotto.app.crypto.KeyCheck
import com.sotto.app.crypto.KeyManager
import com.sotto.app.crypto.PqcProvider
import com.sotto.app.crypto.SessionResetSender
import com.sotto.app.domain.repository.PeerKeys
import com.sotto.app.data.local.dao.BlockedUserDao
import com.sotto.app.data.local.dao.ContactDao
import com.sotto.app.data.local.dao.ConversationDao
import com.sotto.app.data.local.dao.MessageDao
import com.sotto.app.data.local.entity.ContactEntity
import com.sotto.app.data.local.entity.MessageEntity
import com.sotto.app.data.local.entity.PendingUnsendEntity
import com.sotto.app.data.remote.ApiService
import com.sotto.app.data.remote.dto.AckRequest
import com.sotto.app.data.remote.dto.PendingMessageDto
import com.sotto.app.data.remote.dto.SendMessageRequest
import com.sotto.app.data.remote.dto.SendMessageResponse
import com.sotto.app.domain.model.MessageState
import com.sotto.app.domain.repository.CryptoEngine
import com.sotto.app.domain.repository.EncryptedEnvelope
import com.sotto.app.notification.ChatNotificationManager
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import kotlinx.coroutines.flow.first
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/**
 * MessageRepositoryImpl's handling of signatures, session resets and the pending queue,
 * with the relay, database and crypto mocked.
 */
class MessageSigningAndResetTest {
    private val messageDao = mockk<MessageDao>(relaxed = true)
    private val notifications = mockk<ChatNotificationManager>(relaxed = true)
    private val transfers = mockk<com.sotto.app.worker.FileTransfers>(relaxed = true)
    private val fileDrop = mockk<com.sotto.app.data.media.FileDrop>(relaxed = true)
    private val mediaStore = mockk<com.sotto.app.data.media.MediaStore>(relaxed = true)
    private val conversationDao = mockk<ConversationDao>(relaxed = true)
    private val contactDao = mockk<ContactDao>(relaxed = true)
    private val apiService = mockk<ApiService>(relaxed = true)
    private val cryptoEngine = mockk<CryptoEngine>(relaxed = true)
    private val keyManager = mockk<KeyManager>(relaxed = true)
    private val pqcProvider = mockk<PqcProvider>(relaxed = true)
    private val sessionResetSender = mockk<SessionResetSender>(relaxed = true)
    private val blockedUserDao = mockk<BlockedUserDao>(relaxed = true)
    private val resendScheduler = mockk<com.sotto.app.worker.ResendScheduler>(relaxed = true)
    private val backgroundOffers = mockk<com.sotto.app.connection.BackgroundOfferStore>(relaxed = true)
    private val receiveRetries = ReceiveRetries.inMemory()
    private lateinit var repo: MessageRepositoryImpl

    private val pqcContact = ContactEntity(
        userId = "peer", displayName = "Astrid",
        publicIdentityKey = ByteArray(32) { 1 }, publicSigningKey = ByteArray(32) { 2 },
        pqcSigningKey = ByteArray(1952) { 3 },
    )

    private fun b64(bytes: ByteArray) = java.util.Base64.getEncoder().encodeToString(bytes)

    /** Group packets go here; these tests are about one-to-one messages. */
    private val groupRepo = mockk<GroupRepositoryImpl>(relaxed = true)
    private val deliveryLog = mockk<com.sotto.app.connection.DeliveryLog>(relaxed = true)

    @Before
    fun setUp() {
        mockkStatic(android.util.Base64::class)
        every { android.util.Base64.encodeToString(any(), any()) } answers { b64(firstArg()) }
        every { android.util.Base64.decode(any<String>(), any()) } answers {
            java.util.Base64.getDecoder().decode(firstArg<String>())
        }
        mockkStatic(android.util.Log::class)
        every { android.util.Log.w(any(), any<String>()) } returns 0
        every { android.util.Log.e(any(), any(), any()) } returns 0
        every { android.util.Log.i(any(), any()) } returns 0

        every { keyManager.getUserId() } returns "me"
        every { keyManager.getPqcEncapsulationKey() } returns null
        every { keyManager.getLastControlTimestamp(any()) } returns 0L
        coEvery { blockedUserDao.isBlocked(any()) } returns false
        coEvery { messageDao.getById(any()) } returns null
        coEvery { cryptoEngine.verify(any(), any(), any()) } returns true
        every { pqcProvider.verify(any(), any(), any()) } returns true
        coEvery { cryptoEngine.sessionInfo(any()) } returns null

        repo = newRepo()
    }

    private val keyVerifier = mockk<ContactKeyVerifier>(relaxed = true)

    /** A repository as a new process gets it: fresh memory, the same phone storage ([receiveRetries]). */
    private fun newRepo() = MessageRepositoryImpl(
            messageDao = messageDao,
            conversationDao = conversationDao,
            contactDao = contactDao,
            apiService = apiService,
            cryptoEngine = cryptoEngine,
            keyManager = keyManager,
            pqcProvider = pqcProvider,
            sessionResetSender = sessionResetSender,
            notificationManager = notifications,
            keyVerifier = keyVerifier,
            settingsRepository = javax.inject.Provider { throw IllegalStateException("no settings in this test") },
            blockedUserDao = blockedUserDao,
            contactNames = mockk<ContactNameStore>(relaxed = true),
            mediaStore = mediaStore,
            fileDrop = fileDrop,
            transfers = transfers,
            context = mockk<Context>(relaxed = true) {
                // The note a message request gets instead of a photo: the note, then the caption.
                every { getString(R.string.chat_request_media_photo) } returns "📷 A photo was sent before you accepted"
                every { getString(R.string.chat_request_media_with_caption, *anyVararg()) } answers {
                    args.drop(1).flatMap { if (it is Array<*>) it.toList() else listOf(it) }.joinToString("\n\n")
                }
                // An album's line: "📷 2 photos", then its caption.
                every { resources } returns mockk(relaxed = true) {
                    every { getQuantityString(R.plurals.chat_media_photos, any(), *anyVararg()) } answers { "📷 ${secondArg<Int>()} photos" }
                }
                every { getString(R.string.chat_media_with_caption, *anyVararg()) } answers {
                    args.drop(1).flatMap { if (it is Array<*>) it.toList() else listOf(it) }.joinToString(": ")
                }
            },
            groups = javax.inject.Provider { groupRepo },
            resend = resendScheduler,
            backgroundOffers = backgroundOffers,
            receiveRetries = receiveRetries,
            deliveryLog = deliveryLog,
            calls = javax.inject.Provider { mockk(relaxed = true) },
            arrivals = ArrivalTurn(),
        )

    @After
    fun tearDown() = unmockkAll()

    private fun chatDto(id: String, pqcSignature: String = b64(ByteArray(8))) = PendingMessageDto(
        messageId = id, senderId = "peer",
        encryptedBody = b64(byteArrayOf(1, 2, 3)), nonce = b64("""{"dh":"x"}""".toByteArray()),
        signature = b64(ByteArray(64)), pqcSignature = pqcSignature, timestamp = 1_000L,
    )

    private fun controlDto(id: String, json: String, pqcSignature: String = b64(ByteArray(8))) = PendingMessageDto(
        messageId = id, senderId = "peer", encryptedBody = "", nonce = b64(json.toByteArray()),
        signature = b64(ByteArray(64)), pqcSignature = pqcSignature, timestamp = 1_000L,
    )

    private fun stubSendableSession() {
        every { keyManager.sign(any()) } returns ByteArray(64)
        coEvery { contactDao.getByUserId("peer") } returns pqcContact
        coEvery { cryptoEngine.hasSendableSession(any()) } returns true
        coEvery { cryptoEngine.encrypt(any(), any()) } returns EncryptedEnvelope(byteArrayOf(1, 2, 3), byteArrayOf(4, 5, 6))
    }

    @Test
    fun `setting a chat up again leaves the running session alone if the contact has no prekeys`() = runTest {
        val keys = com.sotto.app.crypto.VerifiedKeys("peer", ByteArray(32) { 1 }, ByteArray(32) { 2 }, ByteArray(8) { 4 }, ByteArray(1952) { 3 })
        coEvery { keyVerifier.check("peer") } returns KeyCheck.Known(keys, pqcContact, rotated = false)
        try {
            repo.reEstablishSession("peer")
            fail("Nothing can take the session's place")
        } catch (_: com.sotto.app.domain.repository.PrekeysMissingException) {
        }
        coVerify(exactly = 0) { cryptoEngine.resetSession(any()) }
        coVerify(exactly = 0) { conversationDao.setNeedsSessionReset("peer", false) }

        keys.prekeys = com.sotto.app.crypto.PublicPrekeys("0123456789abcdef", 1L, ByteArray(44), ByteArray(8))
        repo.reEstablishSession("peer")
        coVerifyOrder {
            cryptoEngine.resetSession("peer")
            cryptoEngine.ensureSession(any())
            conversationDao.setNeedsSessionReset("peer", false)
        }
    }

    private fun failed(id: String, to: String = "peer") = MessageEntity(
        id = id, conversationId = "c-$to", senderId = "me", recipientId = to, plaintext = "hi",
        encryptedBody = ByteArray(0), nonce = ByteArray(0), expiresAt = null,
        state = MessageState.FAILED.name, timestamp = System.currentTimeMillis() - 1_000, isOutgoing = true,
    )

    @Test
    fun `messages to a contact with an old Sotto are tried once a run and start no new one`() = runTest {
        stubSendableSession()
        val keys = com.sotto.app.crypto.VerifiedKeys("peer", ByteArray(32) { 1 }, ByteArray(32) { 2 }, ByteArray(8) { 4 }, ByteArray(1952) { 3 })
        coEvery { cryptoEngine.hasSendableSession(any()) } returns false
        coEvery { keyVerifier.check(any()) } returns KeyCheck.Known(keys, pqcContact, rotated = false)
        coEvery { cryptoEngine.encrypt(any(), any()) } throws com.sotto.app.domain.repository.PrekeysMissingException("peer")
        val waiting = listOf(failed("m1"), failed("m2"), failed("m3"), failed("m4", to = "other"))
        coEvery { messageDao.getFailedOutgoingSince(any()) } returns waiting
        for (m in waiting) coEvery { messageDao.getById(m.id) } returns m
        coEvery { messageDao.claimState(any(), any(), any()) } returns 1
        coEvery { messageDao.getPendingUnsends() } returns
            listOf(PendingUnsendEntity("u1", "peer", 0L), PendingUnsendEntity("u2", "third", 0L), PendingUnsendEntity("u3", "third", 0L))
        assertTrue("still waiting", repo.resendFailed())
        for (who in listOf("peer", "other", "third")) coVerify(exactly = 1) { keyVerifier.check(who) }
        verify(exactly = 0) { resendScheduler.schedule() }
    }

    @Test
    fun `the chat knows that a message waits for the contact to update, until one goes`() = runTest {
        stubSendableSession()
        val keys = com.sotto.app.crypto.VerifiedKeys("peer", ByteArray(32) { 1 }, ByteArray(32) { 2 }, ByteArray(8) { 4 }, ByteArray(1952) { 3 })
        coEvery { cryptoEngine.hasSendableSession(any()) } returns false
        coEvery { keyVerifier.check(any()) } returns KeyCheck.Known(keys, pqcContact, rotated = false)
        coEvery { messageDao.getById("m1") } returns failed("m1")
        coEvery { messageDao.claimState(any(), any(), any()) } returns 1
        suspend fun outdated(who: String = "peer") = repo.observeOutdated(who).first()
        coEvery { cryptoEngine.encrypt(any(), any()) } throws java.io.IOException("no connection")
        runCatching { repo.retryFailed("m1") }
        assertFalse("another reason", outdated())
        coEvery { cryptoEngine.encrypt(any(), any()) } throws com.sotto.app.domain.repository.PrekeysMissingException("peer")
        runCatching { repo.retryFailed("m1") }
        assertTrue(outdated())
        assertFalse(outdated("other"))
        coEvery { cryptoEngine.encrypt(any(), any()) } returns EncryptedEnvelope(byteArrayOf(1, 2, 3), byteArrayOf(4, 5, 6))
        runCatching { repo.retryFailed("m1") }
        assertFalse("they updated", outdated())

        coEvery { cryptoEngine.encrypt(any(), any()) } throws com.sotto.app.domain.repository.PrekeysMissingException("peer")
        runCatching { repo.retryFailed("m1") }
        assertTrue(outdated())
        for (other in listOf(KeyCheck.Mismatch("unendorsed"), KeyCheck.NotFound)) {
            coEvery { keyVerifier.check(any()) } returns KeyCheck.Known(keys, pqcContact, rotated = false)
            runCatching { repo.retryFailed("m1") }
            assertTrue(outdated())
            coEvery { keyVerifier.check(any()) } returns other
            runCatching { repo.retryFailed("m1") }
            assertFalse("an update wouldn't help: $other", outdated())
        }
    }

    @Test
    fun `what waits for a contact to update goes once they write in a session we can answer in`() = runTest {
        stubSendableSession()
        val keys = com.sotto.app.crypto.VerifiedKeys("peer", ByteArray(32) { 1 }, ByteArray(32) { 2 }, ByteArray(8) { 4 }, ByteArray(1952) { 3 })
        coEvery { keyVerifier.check(any()) } returns KeyCheck.Known(keys, pqcContact, rotated = false)
        coEvery { cryptoEngine.hasSendableSession(any()) } returns false
        coEvery { cryptoEngine.encrypt(any(), any()) } throws com.sotto.app.domain.repository.PrekeysMissingException("peer")
        coEvery { messageDao.getById("m1") } returns failed("m1")
        coEvery { messageDao.claimState(any(), any(), any()) } returns 1
        runCatching { repo.retryFailed("m1") }
        coEvery { cryptoEngine.decrypt(any(), any()) } returns "Hej".toByteArray()

        // Still the old Sotto: only read.
        coEvery { apiService.fetchPendingMessages() } returns listOf(chatDto("in1"))
        repo.fetchPendingAndWait()
        assertTrue(repo.observeOutdated("peer").first())
        verify(exactly = 0) { resendScheduler.retryNow() }

        coEvery { cryptoEngine.hasSendableSession(any()) } returns true
        coEvery { apiService.fetchPendingMessages() } returns listOf(chatDto("in2"), chatDto("in3"))
        repo.fetchPendingAndWait()
        assertFalse(repo.observeOutdated("peer").first())
        verify(exactly = 1) { resendScheduler.retryNow() }
        verify(exactly = 1) { groupRepo.forgetOutdated("peer") }

        // Or once the user sets the chat up again.
        coEvery { cryptoEngine.hasSendableSession(any()) } returns false
        runCatching { repo.retryFailed("m1") }
        assertTrue(repo.observeOutdated("peer").first())
        keys.prekeys = com.sotto.app.crypto.PublicPrekeys("0123456789abcdef", 1L, ByteArray(44), ByteArray(8))
        repo.reEstablishSession("peer")
        assertFalse(repo.observeOutdated("peer").first())
        verify(exactly = 2) { resendScheduler.retryNow() }
    }

    @Test
    fun `a file for a contact with an old Sotto isn't uploaded`() = runTest {
        val keys = com.sotto.app.crypto.VerifiedKeys("peer", ByteArray(32) { 1 }, ByteArray(32) { 2 }, ByteArray(8) { 4 }, ByteArray(1952) { 3 })
        coEvery { cryptoEngine.hasSendableSession(any()) } returns false
        coEvery { keyVerifier.check("peer") } returns KeyCheck.Known(keys, pqcContact, rotated = false)
        val file = failed("f1").copy(mediaKind = "file", mediaKey = ByteArray(32), mediaState = "uploading")
        coEvery { messageDao.getById("f1") } returns file
        coEvery { messageDao.claimState(any(), any(), any()) } returns 1
        try {
            repo.retryFailed("f1")
            fail("Can't go")
        } catch (_: com.sotto.app.domain.repository.PrekeysMissingException) {
        }
        // Queued before the lookup: the app may be closed during it.
        io.mockk.coVerifyOrder {
            transfers.upload("f1")
            keyVerifier.check("peer")
        }

        // The job finds out before it uploads anything.
        coEvery { messageDao.getById("f1") } returns file.copy(state = MessageState.SENDING.name)
        try {
            repo.finishSend("f1")
            fail("Can't go")
        } catch (_: com.sotto.app.domain.repository.PrekeysMissingException) {
        }
        coVerify(exactly = 0) { apiService.sendMessage(any()) }
        // Only asked whether it's a video still to be compressed.
        io.mockk.verify { fileDrop.isUncompressed("f1") }
        io.mockk.confirmVerified(fileDrop)
    }

    @Test
    fun `no message waits for the keys that move a running chat to a new session`() = runTest {
        stubSendableSession()
        coEvery { cryptoEngine.moveNeedsKeys(any()) } returns true
        repo.moveLookupGapMs = 0
        coEvery { apiService.sendMessage(any()) } returns SendMessageResponse("relay-1", 2_000L)
        val hang = kotlinx.coroutines.CompletableDeferred<com.sotto.app.crypto.VerifiedKeys?>()
        coEvery { keyVerifier.unchangedKeys("peer") } coAnswers { hang.await() }
        repo.sendMessage("conv", "peer", "Hej", null)
        coVerify(exactly = 1) { apiService.sendMessage(any()) }
        val keys = PeerKeys("peer", ByteArray(44) { 1 }, ByteArray(8) { 2 })
        hang.complete(mockk(relaxed = true) { every { toPeerKeys() } returns keys })
        coVerify(timeout = 5_000) { cryptoEngine.offerMove(keys) }

        coEvery { keyVerifier.unchangedKeys("peer") } throws java.io.IOException("down")
        repo.sendMessage("conv", "peer", "Hej", null)
        coVerify(timeout = 5_000, exactly = 2) { keyVerifier.unchangedKeys("peer") }
        coVerify(exactly = 2) { apiService.sendMessage(any()) }
    }

    @Test
    fun `new keys found elsewhere while a message is sealed don't make it fail`() = runTest {
        stubSendableSession()
        coEvery { apiService.sendMessage(any()) } returns SendMessageResponse("relay-1", 2_000L)
        val changed = pqcContact.copy(publicIdentityKey = ByteArray(44) { 9 })
        val newKeys = PeerKeys("peer", changed.publicIdentityKey, ByteArray(8) { 2 })
        coEvery { cryptoEngine.encrypt(match { it.publicIdentityKey.contentEquals(pqcContact.publicIdentityKey) }, any()) } answers {
            // The sessions have moved to the new keys, the contact not yet.
            coEvery { cryptoEngine.hasSendableSession(any()) } returns false
            throw SecurityException("No ML-KEM key")
        }
        coEvery { keyVerifier.check("peer") } returns
            KeyCheck.Known(mockk(relaxed = true) { every { toPeerKeys() } returns newKeys }, changed, rotated = false)
        repo.sendMessage("conv", "peer", "Hej", null)
        coVerify(exactly = 1) { cryptoEngine.encrypt(newKeys, any()) }
        coVerify(exactly = 1) { apiService.sendMessage(any()) }
    }

    @Test
    fun `a message signed with new keys opens although another check has just taken them up`() = runTest {
        val changed = pqcContact.copy(publicIdentityKey = ByteArray(44) { 9 }, publicSigningKey = ByteArray(44) { 8 })
        coEvery { contactDao.getByUserId("peer") } returns pqcContact
        coEvery { cryptoEngine.verify(any(), any(), any()) } answers { thirdArg<ByteArray>().contentEquals(changed.publicSigningKey) }
        coEvery { keyVerifier.check("peer") } returns KeyCheck.Known(mockk(relaxed = true), changed, rotated = false)
        coEvery { cryptoEngine.decrypt(any(), any()) } returns "Hej".toByteArray()
        coEvery { apiService.fetchPendingMessages() } returns listOf(chatDto("m1"))
        repo.fetchPendingAndWait()
        coVerify(exactly = 1) { cryptoEngine.decrypt(match { it.publicIdentityKey.contentEquals(changed.publicIdentityKey) }, any()) }
    }

    // ── ML-DSA signing ──────────────────────────────────────────────────────

    @Test
    fun `a message whose ML-DSA signing fails is not sent and shows as failed`() = runTest {
        stubSendableSession()
        every { keyManager.getMlDsaPrivateKey() } returns ByteArray(32) { 7 }
        every { pqcProvider.sign(any(), any()) } throws IllegalStateException("provider broke")

        try {
            repo.sendMessage("conv", "peer", "Hej Astrid", null)
            fail("expected the send to fail")
        } catch (e: IllegalStateException) {
            assertEquals("provider broke", e.message)
        }

        coVerify(exactly = 0) { apiService.sendMessage(any()) }
        coVerify { messageDao.updateState(any(), MessageState.FAILED.name) }
    }

    // ── Automatic resend ────────────────────────────────────────────────────

    private fun failedText(id: String, to: String = "peer", writtenAt: Long = System.currentTimeMillis()) = MessageEntity(
        id = id, conversationId = "c", senderId = "me", recipientId = to,
        encryptedBody = ByteArray(0), nonce = ByteArray(0), plaintext = "Hej", state = MessageState.FAILED.name,
        timestamp = writtenAt, expiresAt = null, isOutgoing = true,
    )

    @Test
    fun `a message that fails to send is handed to the automatic resend`() = runTest {
        stubSendableSession()
        coEvery { apiService.sendMessage(any()) } throws java.io.IOException("timeout")

        runCatching { repo.sendMessage("conv", "peer", "Hej", null) }

        coVerify { messageDao.updateState(any(), MessageState.FAILED.name) }
        coVerify { resendScheduler.schedule() }
    }

    @Test
    fun `a message the automatic resend already took isn't sent again by a tap`() = runTest {
        stubSendableSession()
        every { keyManager.getUserId() } returns "me"
        coEvery { messageDao.getById("m1") } returns failedText("m1")
        coEvery { messageDao.claimState("m1", MessageState.FAILED.name, MessageState.SENDING.name) } returns 0

        repo.retryFailed("m1")

        coVerify(exactly = 0) { apiService.sendMessage(any()) }
    }

    @Test
    fun `the automatic resend sends fresh failed messages, with their own id, but not to someone blocked`() = runTest {
        stubSendableSession()
        every { keyManager.getUserId() } returns "me"
        val fresh = failedText("m2")
        val toBlocked = failedText("m3", to = "blocked")
        coEvery { messageDao.getFailedOutgoingSince(any()) } returnsMany listOf(listOf(fresh, toBlocked), listOf(toBlocked))
        coEvery { messageDao.getById("m2") } returns fresh
        coEvery { messageDao.claimState("m2", MessageState.FAILED.name, MessageState.SENDING.name) } returns 1
        coEvery { blockedUserDao.isBlocked("blocked") } returns true
        coEvery { apiService.sendMessage(any()) } returns mockk(relaxed = true)

        val waiting = repo.resendFailed()

        coVerify { apiService.sendMessage(match { it.clientMessageId == "m2" }) }
        coVerify(exactly = 0) { apiService.sendMessage(match { it.recipientId == "blocked" }) }
        // Only the blocked one is left, and it doesn't count as waiting.
        assertEquals(false, waiting)
    }

    @Test
    fun `Diagnostics times a send from when the user first sent it, a resend included`() = runTest {
        stubSendableSession()
        every { keyManager.getUserId() } returns "me"
        coEvery { apiService.sendMessage(any()) } returns SendMessageResponse("relay-1", 2_000L)
        val before = System.currentTimeMillis()
        repo.sendMessage("conv", "peer", "Hej", null)
        io.mockk.verify(exactly = 1) { deliveryLog.sent(match { it >= before }, any()) }

        val failed = failedText("m2", writtenAt = 1_234L)
        coEvery { messageDao.getById("m2") } returns failed
        coEvery { messageDao.claimState("m2", MessageState.FAILED.name, MessageState.SENDING.name) } returns 1
        repo.retryFailed("m2")
        io.mockk.verify(exactly = 1) { deliveryLog.sent(1_234L, any()) }
    }

    @Test
    fun `a voice message's upload time isn't a slow send`() = runTest {
        stubSendableSession()
        every { keyManager.getUserId() } returns "me"
        coEvery { apiService.sendMessage(any()) } returns SendMessageResponse("relay-1", 2_000L)
        val voice = failedText("m4", writtenAt = 1_234L).copy(mediaKind = com.sotto.app.domain.model.MediaKind.VOICE.wire, mediaKey = ByteArray(32))
        coEvery { messageDao.getById("m4") } returns voice
        coEvery { mediaStore.load("m4", any()) } returns ByteArray(2_000) { 1 }
        coEvery { messageDao.claimState("m4", MessageState.FAILED.name, MessageState.SENDING.name) } returns 1
        repo.retryFailed("m4")
        coVerify(exactly = 1) { apiService.sendMessage(match { it.clientMessageId == "m4" }) }
        io.mockk.verify(exactly = 0) { deliveryLog.sent(any(), any()) }
    }

    @Test
    fun `a failing Ed25519 signature fails the message too, instead of leaving it sending`() = runTest {
        stubSendableSession()
        every { keyManager.sign(any()) } throws IllegalStateException("No signing key available")

        runCatching { repo.sendMessage("conv", "peer", "Hej", null) }

        coVerify(exactly = 0) { apiService.sendMessage(any()) }
        coVerify { messageDao.updateState(any(), MessageState.FAILED.name) }
    }

    @Test
    fun `a message carries both signatures, and without an ML-DSA key it isn't sent`() = runTest {
        stubSendableSession()
        val sent = mutableListOf<SendMessageRequest>()
        coEvery { apiService.sendMessage(capture(sent)) } returns SendMessageResponse("relay-1", 2_000L)
        every { pqcProvider.sign(any(), any()) } returns ByteArray(16) { 5 }

        every { keyManager.getMlDsaPrivateKey() } returns ByteArray(32) { 7 }
        assertEquals(MessageState.SENT, repo.sendMessage("conv", "peer", "Hej", null).state)
        assertEquals(b64(ByteArray(16) { 5 }), sent.single().pqcSignature)
        assertTrue(sent.single().signature.isNotEmpty())

        // No classical-only send: the receiver would refuse it anyway.
        every { keyManager.getMlDsaPrivateKey() } returns null
        runCatching { repo.sendMessage("conv", "peer", "Hej igen", null) }
        assertEquals(1, sent.size)
    }

    @Test
    fun `a message from a contact we hold no ML-DSA key for is not accepted on Ed25519 alone`() = runTest {
        coEvery { contactDao.getByUserId("peer") } returns pqcContact.copy(pqcSigningKey = ByteArray(0))
        coEvery { apiService.fetchPendingMessages() } returns listOf(chatDto("m1"))

        repo.fetchPendingAndWait()

        coVerify(exactly = 0) { cryptoEngine.decrypt(any(), any()) }
    }

    @Test
    fun `a session reset whose ML-DSA signing fails is not sent`() = runTest {
        val sender = SessionResetSender(keyManager, pqcProvider, apiService)
        every { keyManager.getMlDsaPrivateKey() } returns ByteArray(32)
        every { pqcProvider.sign(any(), any()) } throws IllegalStateException("provider broke")
        every { keyManager.sign(any()) } returns ByteArray(64)

        runCatching { sender.send("peer") }.let { assertTrue(it.isFailure) }

        coVerify(exactly = 0) { apiService.sendMessage(any()) }
    }

    @Test
    fun `a message from a PQC contact without ML-DSA is held two syncs, then rejected, never decrypted`() = runTest {
        coEvery { contactDao.getByUserId("peer") } returns pqcContact
        coEvery { apiService.fetchPendingMessages() } returns listOf(chatDto("m1", pqcSignature = ""))

        repo.fetchPendingAndWait()
        repo.fetchPendingAndWait()
        coVerify(exactly = 0) { apiService.acknowledgeMessages(any()) }

        repo.fetchPendingAndWait()
        coVerify(exactly = 1) { apiService.acknowledgeMessages(AckRequest(listOf("m1"))) }
        coVerify(exactly = 1) { messageDao.insert(match<MessageEntity> { it.id == "m1" && it.state == MessageState.REJECTED.name }) }
        coVerify(exactly = 0) { cryptoEngine.decrypt(any(), any()) }
    }

    @Test
    fun `a session reset from a PQC contact without ML-DSA is never applied`() = runTest {
        coEvery { contactDao.getByUserId("peer") } returns pqcContact
        val now = System.currentTimeMillis()
        coEvery { apiService.fetchPendingMessages() } returns
            listOf(controlDto("c1", """{"ctrl":"session_reset","ts":$now,"n":"ab"}""", pqcSignature = ""))

        repeat(3) { repo.fetchPendingAndWait() }

        coVerify(exactly = 1) { apiService.acknowledgeMessages(AckRequest(listOf("c1"))) }
        coVerify(exactly = 0) { cryptoEngine.resetSession(any()) }
    }

    // ── Session resets after undecryptable messages ─────────────────────────

    /** Three syncs of an undecryptable [id]: the third gives up on it (and may send a reset). */
    private suspend fun failToDecrypt(id: String) {
        coEvery { cryptoEngine.decrypt(any(), any()) } throws SecurityException("No session could decrypt the message")
        coEvery { apiService.fetchPendingMessages() } returns listOf(chatDto(id))
        repeat(3) { repo.fetchPendingAndWait() }
    }

    @Test
    fun `tries count across processes, so a phone that stops Sotto between syncs still gives up and asks for a reset`() = runTest {
        // Samsung stopped Sotto after each push: a new process every sync. The count used to
        // start again each time, so the message (and all after it) was held for good.
        coEvery { contactDao.getByUserId("peer") } returns pqcContact
        coEvery { cryptoEngine.decrypt(any(), any()) } throws SecurityException("No session could decrypt the message")
        coEvery { apiService.fetchPendingMessages() } returns listOf(chatDto("lost"))

        repeat(3) { newRepo().fetchPendingAndWait() }

        coVerify(exactly = 1) { messageDao.insert(match<MessageEntity> { it.id == "lost" && it.state == MessageState.DECRYPT_FAILED.name }) }
        coVerify(exactly = 1) { apiService.acknowledgeMessages(AckRequest(listOf("lost"))) }
        coVerify(exactly = 1) { sessionResetSender.send("peer", any(), any()) }
    }

    @Test
    fun `one broken session gets one session reset, however many messages fail`() = runTest {
        coEvery { contactDao.getByUserId("peer") } returns pqcContact

        failToDecrypt("m1")
        failToDecrypt("m2")

        coVerify(exactly = 1) { messageDao.insert(match<MessageEntity> { it.id == "m2" && it.state == MessageState.DECRYPT_FAILED.name }) }
        coVerify(exactly = 1) { sessionResetSender.send("peer", any(), any()) }
    }

    @Test
    fun `a message whose keys were deleted shows as unopenable at once, without a session reset`() = runTest {
        coEvery { contactDao.getByUserId("peer") } returns pqcContact
        coEvery { cryptoEngine.decrypt(any(), any()) } throws com.sotto.app.domain.repository.LostMessageException("late")
        coEvery { apiService.fetchPendingMessages() } returns (1..5).map { chatDto("m$it") } andThen emptyList()

        repo.fetchPendingAndWait()

        coVerify(exactly = 5) { messageDao.insert(match { it.state == MessageState.DECRYPT_FAILED.name }) }
        coVerify(exactly = 0) { sessionResetSender.send(any(), any(), any()) }
    }

    @Test
    fun `a session that breaks again after working gets another reset`() = runTest {
        coEvery { contactDao.getByUserId("peer") } returns pqcContact

        failToDecrypt("m1")
        coVerify(exactly = 1) { sessionResetSender.send("peer", any(), any()) }

        // The peer started a new session: their next message decrypts.
        coEvery { cryptoEngine.decrypt(any(), any()) } returns "Hej".toByteArray()
        coEvery { apiService.fetchPendingMessages() } returns listOf(chatDto("ok"))
        repo.fetchPendingAndWait()

        failToDecrypt("m2")
        coVerify(exactly = 2) { sessionResetSender.send("peer", any(), any()) }
    }

    @Test
    fun `a reset that could not be sent is tried again on the next failure`() = runTest {
        coEvery { contactDao.getByUserId("peer") } returns pqcContact
        coEvery { sessionResetSender.send(any(), any(), any()) } throws IllegalStateException("relay down") andThen Unit

        failToDecrypt("m1")
        failToDecrypt("m2")

        coVerify(exactly = 2) { sessionResetSender.send("peer", any(), any()) }
    }

    @Suppress("UNCHECKED_CAST")
    private fun sessionResetSentTo(): MutableMap<String, Long> =
        MessageRepositoryImpl::class.java.getDeclaredField("sessionResetSentTo")
            .apply { isAccessible = true }.get(repo) as MutableMap<String, Long>

    private fun prune() = MessageRepositoryImpl::class.java.getDeclaredMethod("pruneInMemoryMaps")
        .apply { isAccessible = true }.invoke(repo)

    @Test
    fun `past 200 peers only the oldest resets are forgotten`() {
        val sent = sessionResetSentTo()
        (1..200).forEach { sent["peer-$it"] = 1_000L + it }
        prune()
        assertEquals(200, sent.size)

        sent["peer-201"] = 5_000L
        sent["peer-202"] = 5_001L
        prune()
        assertEquals(200, sent.size)
        assertTrue("peer-1" !in sent && "peer-2" !in sent)
        assertTrue("peer-3" in sent && "peer-202" in sent)
    }

    // ── Interrupted sends ───────────────────────────────────────────────────

    @Test
    fun `interrupted sends are marked failed for the user to retry`() = runTest {
        val stuck = listOf("s1", "s2").map { id ->
            mockk<MessageEntity> {
                every { this@mockk.id } returns id
                every { mediaKind } returns null
                every { groupId } returns null
            }
        }
        coEvery { messageDao.getSendingMessages() } returns stuck
        coEvery { messageDao.getDownloadingMessages() } returns emptyList()
        coEvery { messageDao.getSendingGroupMessages() } returns emptyList()

        repo.failInterruptedSends()

        coVerify { messageDao.updateState("s1", MessageState.FAILED.name) }
        coVerify { messageDao.updateState("s2", MessageState.FAILED.name) }
        coVerify(exactly = 0) { apiService.sendMessage(any()) }
    }

    @Test
    fun `a file send its background job still owns is left to it`() = runTest {
        val file = MessageEntity(
            id = "f1", conversationId = "c", senderId = "me", recipientId = "peer",
            encryptedBody = ByteArray(0), nonce = ByteArray(0), plaintext = "", state = MessageState.SENDING.name,
            timestamp = 1, expiresAt = null, isOutgoing = true, mediaKind = "file", mediaState = "uploading",
        )
        val orphan = file.copy(id = "f2")
        coEvery { messageDao.getSendingMessages() } returns listOf(file, orphan)
        coEvery { messageDao.getDownloadingMessages() } returns emptyList()
        coEvery { messageDao.getSendingGroupMessages() } returns emptyList()
        every { transfers.isQueued("f1", true) } returns true
        every { transfers.isQueued("f2", true) } returns false

        repo.failInterruptedSends()

        coVerify(exactly = 0) { messageDao.updateState("f1", any()) }
        coVerify { messageDao.updateState("f2", MessageState.FAILED.name) }
    }

    @Test
    fun `a delivered file the store refused shows as not sent and a tap retries only the file`() = runTest {
        val file = MessageEntity(
            id = "f3", conversationId = "c", senderId = "me", recipientId = "peer",
            encryptedBody = ByteArray(0), nonce = ByteArray(0), plaintext = "", state = MessageState.DELIVERED.name,
            timestamp = 1, expiresAt = null, isOutgoing = true, mediaKind = "file", mediaState = "uploading",
        )
        every { keyManager.getUserId() } returns "me"
        coEvery { messageDao.getById("f3") } returns file

        repo.markSendFailed("f3")

        // The message stays delivered (a resend would be dropped as a copy); the file is marked.
        coVerify(exactly = 0) { messageDao.updateState("f3", any()) }
        coVerify { messageDao.setMediaState("f3", "unsent") }

        coEvery { messageDao.getById("f3") } returns file.copy(mediaState = "unsent")
        repo.retryFile("f3")

        coVerify { messageDao.setMediaState("f3", "uploading") }
        coVerify { transfers.upload("f3") }
        coVerify(exactly = 0) { apiService.sendMessage(match { it.clientMessageId == "f3" }) }
    }

    @Test
    fun `a file whose message never went out isn't treated as only the file missing`() = runTest {
        val file = MessageEntity(
            id = "f5", conversationId = "c", senderId = "me", recipientId = "peer",
            encryptedBody = ByteArray(0), nonce = ByteArray(0), plaintext = "", state = MessageState.FAILED.name,
            timestamp = 1, expiresAt = null, isOutgoing = true, mediaKind = "file", mediaState = "uploading",
        )
        every { keyManager.getUserId() } returns "me"
        coEvery { messageDao.getById("f5") } returns file

        repo.markSendFailed("f5")

        coVerify(exactly = 0) { messageDao.setMediaState("f5", any()) }
        coVerify(exactly = 0) { apiService.sendMessage(any()) }
    }

    @Test
    fun `a contact's word that they have our file marks it delivered, and only that file`() = runTest {
        every { keyManager.getUserId() } returns "me"
        coEvery { contactDao.getByUserId("peer") } returns pqcContact
        coEvery { messageDao.getOutgoingFilesNotReceived("peer") } returns listOf("other", "f4")
        val theirId = ReceiptManager.relayMessageId("me", "f4")
        coEvery { cryptoEngine.decrypt(any(), any()) } returns
            com.sotto.app.domain.model.FileUpdatePayload.encodeGot(theirId).toByteArray()
        coEvery { apiService.fetchPendingMessages() } returns listOf(chatDto("u1"))

        repo.fetchPendingAndWait()

        coVerify { messageDao.setMediaState("f4", "received") }
        coVerify(exactly = 0) { messageDao.setMediaState("other", any()) }
        coVerify(exactly = 0) { messageDao.insert(any()) }
    }

    // ── The pending queue ───────────────────────────────────────────────────

    @Test
    fun `a message that waited long on the relay is noticed as late, by the relay's clock`() = runTest {
        coEvery { blockedUserDao.isBlocked("peer") } returns true // dropped and ACKed, the simplest way through
        val arrived = 1_764_000_000_000L
        coEvery { apiService.fetchPendingMessages() } returnsMany listOf(
            listOf(chatDto("late").copy(timestamp = arrived), chatDto("later").copy(timestamp = arrived + 600_000)),
            emptyList(),
        )
        every { apiService.relayTimeOfLastFetch() } returns arrived + 25 * 60_000

        repo.fetchPendingAndWait()

        // The oldest one counts: 25 minutes.
        verify { backgroundOffers.noticedLate(25 * 60_000L, any()) }
    }

    @Test
    fun `a held message, back on every sync, isn't counted as late`() = runTest {
        coEvery { contactDao.getByUserId("peer") } returns pqcContact
        val arrived = 1_764_000_000_000L
        // Missing its post-quantum signature: held, not ACKed.
        coEvery { apiService.fetchPendingMessages() } returnsMany listOf(listOf(chatDto("held", pqcSignature = "").copy(timestamp = arrived)), emptyList())
        every { apiService.relayTimeOfLastFetch() } returns arrived + 25 * 60_000

        repo.fetchPendingAndWait()

        verify(exactly = 0) { backgroundOffers.noticedLate(any(), any()) }
    }

    @Test
    fun `held messages at the front don't block those behind them`() = runTest {
        coEvery { contactDao.getByUserId("peer") } returns pqcContact
        coEvery { blockedUserDao.isBlocked("other") } returns true // dropped and ACKed: the simplest way through
        val held = (1..com.sotto.app.data.remote.ApiService.PENDING_PAGE_SIZE).map { chatDto("h$it", pqcSignature = "") }
        val behind = (1..3).map { chatDto("b$it").copy(senderId = "other") }
        coEvery { apiService.fetchPendingMessages() } returns held
        coEvery { apiService.fetchPendingMessages(any()) } returns held + behind

        repo.fetchPendingAndWait()

        coVerify { apiService.fetchPendingMessages(100) }
        coVerify { apiService.acknowledgeMessages(match { it.messageIds.toSet() == setOf("b1", "b2", "b3") }) }
    }

    @Test
    fun `a message fetched soon after it arrived, or without the relay's clock, isn't late`() = runTest {
        coEvery { blockedUserDao.isBlocked("peer") } returns true
        val arrived = 1_764_000_000_000L
        coEvery { apiService.fetchPendingMessages() } returnsMany listOf(listOf(chatDto("quick").copy(timestamp = arrived)), emptyList())
        every { apiService.relayTimeOfLastFetch() } returns arrived + 2_000
        repo.fetchPendingAndWait()

        coEvery { apiService.fetchPendingMessages() } returnsMany listOf(listOf(chatDto("unknown").copy(timestamp = arrived)), emptyList())
        every { apiService.relayTimeOfLastFetch() } returns null
        repo.fetchPendingAndWait()

        verify(exactly = 0) { backgroundOffers.noticedLate(any(), any()) }
    }

    @Test
    fun `full pages that make progress stop after 25 pages, 500 messages`() = runTest {
        coEvery { blockedUserDao.isBlocked("peer") } returns true // dropped and ACKed: progress every page
        var page = 0
        coEvery { apiService.fetchPendingMessages() } answers {
            page++
            (1..com.sotto.app.data.remote.ApiService.PENDING_PAGE_SIZE).map { chatDto("p$page-$it") }
        }

        repo.fetchPendingAndWait()

        assertEquals(25, page)
        coVerify(exactly = 25) { apiService.acknowledgeMessages(any()) }
    }

    @Test
    fun `a full page without progress stops after one page`() = runTest {
        coEvery { contactDao.getByUserId("peer") } returns pqcContact
        var page = 0
        coEvery { apiService.fetchPendingMessages() } answers {
            page++
            (1..com.sotto.app.data.remote.ApiService.PENDING_PAGE_SIZE).map { chatDto("q$it", pqcSignature = "") } // held, not ACKed
        }

        repo.fetchPendingAndWait()

        assertEquals(1, page)
    }

    // ── Control message freshness ───────────────────────────────────────────

    @Test
    fun `a signed session reset without a timestamp is dropped`() = runTest {
        coEvery { contactDao.getByUserId("peer") } returns pqcContact
        coEvery { apiService.fetchPendingMessages() } returns
            listOf(controlDto("c1", """{"ctrl":"session_reset","n":"ab"}"""))

        repo.fetchPendingAndWait()

        coVerify(exactly = 1) { apiService.acknowledgeMessages(AckRequest(listOf("c1"))) }
        coVerify(exactly = 0) { cryptoEngine.resetSession(any()) }
    }

    @Test
    fun `a signed session reset with a timestamp is applied, and the app always sends one`() = runTest {
        coEvery { contactDao.getByUserId("peer") } returns pqcContact
        val now = System.currentTimeMillis()
        coEvery { apiService.fetchPendingMessages() } returns
            listOf(controlDto("c2", """{"ctrl":"session_reset","ts":$now,"n":"ab"}"""))

        repo.fetchPendingAndWait()
        coVerify(exactly = 1) { cryptoEngine.resetSession("peer") }

        val sender = SessionResetSender(keyManager, pqcProvider, apiService)
        every { keyManager.getMlDsaPrivateKey() } returns ByteArray(32) { 7 }
        every { pqcProvider.sign(any(), any()) } returns ByteArray(16) { 5 }
        every { keyManager.sign(any()) } returns ByteArray(64)
        val sent = slot<SendMessageRequest>()
        coEvery { apiService.sendMessage(capture(sent)) } returns SendMessageResponse("r", 1L)
        sender.send("peer")
        val ctrl = String(java.util.Base64.getDecoder().decode(sent.captured.nonce))
        assertTrue(ctrl, Regex(""""ts":\d+""").containsMatchIn(ctrl))
    }

    @Test
    fun `a session reset signed with new, endorsed keys is applied`() = runTest {
        coEvery { contactDao.getByUserId("peer") } returns pqcContact
        val rotated = pqcContact.copy(publicSigningKey = ByteArray(32) { 9 })
        // Only the new keys verify it.
        coEvery { cryptoEngine.verify(any(), any(), any()) } answers { thirdArg<ByteArray>().contentEquals(rotated.publicSigningKey) }
        coEvery { keyVerifier.check("peer") } returns com.sotto.app.crypto.KeyCheck.Known(mockk(relaxed = true), rotated, rotated = true)
        coEvery { apiService.fetchPendingMessages() } returns
            listOf(controlDto("c3", """{"ctrl":"session_reset","ts":${System.currentTimeMillis()},"n":"ab"}"""))

        repo.fetchPendingAndWait()

        coVerify(exactly = 1) { cryptoEngine.resetSession("peer") }
    }

    /** The key change a chat still owes, as [KeyManager] keeps it. */
    private fun stubOwed(): () -> Long {
        var owed = 0L
        every { keyManager.getOwedKeyChange("peer") } answers { owed }
        every { keyManager.setOwedKeyChange("peer", any()) } answers { owed = secondArg() }
        every { keyManager.clearOwedKeyChange("peer") } answers { owed = 0 }
        return { owed }
    }

    private fun keyLines(times: Int) = coVerify(exactly = times) {
        messageDao.insert(match { it.state == MessageState.KEY_ROTATED_REMOTE.name && it.conversationId == "conv" })
    }

    @Test
    fun `new keys are noted in the chat, and in one deleted before only once there is a new one`() = runTest {
        val owed = stubOwed()
        coEvery { contactDao.getByUserId("peer") } returns pqcContact
        coEvery { conversationDao.getByContactId("peer") } returns conversation(true)
        repo.keysChanged("peer", System.currentTimeMillis())
        keyLines(1)
        assertEquals(0L, owed())

        coEvery { conversationDao.getByContactId("peer") } returns null
        repo.keysChanged("peer", System.currentTimeMillis())
        coVerify(exactly = 0) { conversationDao.getOrInsert(any()) }
        keyLines(1)
        coVerify(exactly = 2) { groupRepo.keysRotated("peer") }

        // Their next message makes the chat, and that has the line.
        coEvery { conversationDao.getOrInsert(any()) } answers {
            coEvery { conversationDao.getByContactId("peer") } returns conversation(true)
            "conv"
        }
        coEvery { cryptoEngine.verify(any(), any(), any()) } returns true
        coEvery { cryptoEngine.decrypt(any(), any()) } returns "Hej".toByteArray()
        coEvery { apiService.fetchPendingMessages() } returns listOf(chatDto("m1"))
        repo.fetchPendingAndWait()
        keyLines(2)
        assertEquals(0L, owed())
    }

    @Test
    fun `a line about new keys that can't be written stays owed, and one for a group's member isn't`() = runTest {
        val owed = stubOwed()
        coEvery { contactDao.getByUserId("peer") } returns pqcContact
        coEvery { conversationDao.getByContactId("peer") } returns conversation(true)
        coEvery { messageDao.insert(any()) } throws java.io.IOException("full")
        repo.keysChanged("peer", System.currentTimeMillis())
        assertTrue(owed() > 0)
        // Their next message finds the chat, and the line goes in with it.
        coEvery { messageDao.insert(any()) } returns Unit
        coEvery { cryptoEngine.verify(any(), any(), any()) } returns true
        coEvery { cryptoEngine.decrypt(any(), any()) } returns "Hej".toByteArray()
        coEvery { apiService.fetchPendingMessages() } returns listOf(chatDto("m1"))
        repo.fetchPendingAndWait()
        assertEquals(0L, owed())

        coEvery { contactDao.getByUserId("peer") } returns pqcContact.copy(groupOnly = true)
        repo.keysChanged("peer", System.currentTimeMillis())
        assertEquals(0L, owed())
    }

    @Test
    fun `the same change said twice is one line, and a removed contact's is forgotten`() = runTest {
        val owed = stubOwed()
        coEvery { contactDao.getByUserId("peer") } returns pqcContact
        coEvery { conversationDao.getByContactId("peer") } returns conversation(true)
        val ids = mutableListOf<MessageEntity>()
        coEvery { messageDao.insert(capture(ids)) } returns Unit
        repo.keysChanged("peer", 5)
        repo.keysChanged("peer", 5) // REPLACE: the same id is the same line
        assertEquals(listOf("keychange-peer-5", "keychange-peer-5"), ids.map { it.id })

        keyManager.setOwedKeyChange("peer", 7)
        repo.forgetOwedKeyChange("peer")
        assertEquals(0L, owed())
        verify(exactly = 1) { keyManager.endKeyChange("peer") }
    }

    @Test
    fun `a change that comes while an older one's line is written gets its own`() = runTest {
        val owed = stubOwed()
        keyManager.setOwedKeyChange("peer", 1)
        coEvery { contactDao.getByUserId("peer") } returns pqcContact
        coEvery { conversationDao.getByContactId("peer") } returns conversation(true)
        val lines = mutableListOf<MessageEntity>()
        coEvery { messageDao.insert(any()) } coAnswers {
            kotlinx.coroutines.delay(10)
            lines += firstArg<MessageEntity>()
        }
        val before = System.currentTimeMillis()
        val older = launch { repo.showOwedKeyChange("peer") }
        testScheduler.runCurrent()
        repo.keysChanged("peer", System.currentTimeMillis())
        older.join()
        assertEquals(2, lines.map { it.id }.toSet().size)
        assertEquals(0L, owed())
        // Dated when written: a history limit would delete one from back then.
        assertTrue(lines.all { it.timestamp >= before })

        // The older one's line done, a newer change whose line failed is still owed.
        keyManager.setOwedKeyChange("peer", 1)
        coEvery { messageDao.insert(any()) } coAnswers {
            if (!firstArg<MessageEntity>().id.endsWith("-1")) throw java.io.IOException("full")
            kotlinx.coroutines.delay(10)
        }
        val again = launch { repo.showOwedKeyChange("peer") }
        testScheduler.runCurrent()
        repo.keysChanged("peer", System.currentTimeMillis())
        again.join()
        assertTrue(owed() > 1)
    }

    // ── Message requests bring text only ────────────────────────────────────

    // ── Unsending (ADR-36) ─────────────────────────────────────────────────

    private fun received(id: String, from: String = "peer") = MessageEntity(
        id = id, conversationId = "conv", senderId = from, recipientId = "me",
        encryptedBody = ByteArray(0), nonce = ByteArray(0), plaintext = "Hemligt", state = MessageState.DELIVERED.name,
        timestamp = 900L, expiresAt = null, isOutgoing = false,
    )

    private suspend fun receiveUnsend(of: String) {
        coEvery { contactDao.getByUserId("peer") } returns pqcContact
        coEvery { conversationDao.getByContactId("peer") } returns conversation(true)
        coEvery { cryptoEngine.decrypt(any(), any()) } returns com.sotto.app.domain.model.UnsendPayload.encode(of).toByteArray()
        coEvery { apiService.fetchPendingMessages() } returns listOf(chatDto("u1"))
        repo.fetchPendingAndWait()
    }

    @Test
    fun `a contact's unsend empties their message and is no message of its own`() = runTest {
        coEvery { messageDao.getById("m1") } returns received("m1")
        receiveUnsend("m1")
        // Emptied and taken off the chat's unread count in one step of the database (UnreadSqlTest).
        coVerify { messageDao.wipeReceivedUnsent("conv", "m1") }
        coVerify { messageDao.setQuotesOf("conv", "m1", com.sotto.app.domain.model.UnsendPayload.UNSENT_QUOTE) }
        coVerify(exactly = 0) { messageDao.insert(any()) }
        coVerify { apiService.acknowledgeMessages(AckRequest(listOf("u1"))) }
    }

    @Test
    fun `an unsend can't touch our own messages or someone else's`() = runTest {
        coEvery { messageDao.getById("ours") } returns received("ours").copy(senderId = "me", recipientId = "peer", isOutgoing = true)
        receiveUnsend("ours")
        coEvery { messageDao.getById("other") } returns received("other", from = "someone-else")
        receiveUnsend("other")
        coVerify(exactly = 0) { messageDao.wipeUnsent(any(), any()) }
        coVerify(exactly = 0) { messageDao.wipeReceivedUnsent(any(), any()) }
    }

    @Test
    fun `unsending tells the contact under one id, and goes again until the relay has it`() = runTest {
        stubSendableSession()
        val ours = failedText("m1").copy(state = MessageState.SENT.name)
        coEvery { messageDao.getById("m1") } returns ours
        coEvery { messageDao.claimUnsend("m1", MessageState.SENT.name, "peer", any()) } returns true
        coEvery { conversationDao.getByContactId("peer") } returns conversation(true)
        coEvery { apiService.sendMessage(any()) } throws java.io.IOException("offline")

        repo.unsend("m1")

        coVerify { messageDao.wipeUnsent("m1", MessageState.UNSENDING.name) }
        coVerify { resendScheduler.schedule() }
        coVerify(exactly = 0) { messageDao.claimState("m1", MessageState.UNSENDING.name, MessageState.UNSENT.name) }
        coVerify(exactly = 0) { messageDao.deletePendingUnsend(any()) }

        // Back online: the automatic resend takes it, under the same id as before.
        val sent = mutableListOf<SendMessageRequest>()
        coEvery { apiService.sendMessage(capture(sent)) } returns SendMessageResponse("r1", 2_000L)
        coEvery { messageDao.getFailedOutgoingSince(any()) } returns emptyList()
        coEvery { messageDao.getPendingUnsends() } returns listOf(PendingUnsendEntity("m1", "peer", 0L))
        assertEquals(false, repo.resendFailed())
        assertEquals(listOf("unsend:m1"), sent.map { it.clientMessageId })
        coVerify { messageDao.deletePendingUnsend("m1") }
        coVerify { messageDao.claimState("m1", MessageState.UNSENDING.name, MessageState.UNSENT.name) }
        val payload = com.sotto.app.domain.model.UnsendPayload.encode(ReceiptManager.relayMessageId("me", "m1"))
        coVerify { cryptoEngine.encrypt(any(), match { String(it, Charsets.UTF_8) == payload }) }
    }

    @Test
    fun `a message being sent right now isn't unsent`() = runTest {
        stubSendableSession()
        coEvery { messageDao.getById("m1") } returns failedText("m1")
        coEvery { messageDao.claimUnsend("m1", MessageState.FAILED.name, "peer", any()) } returns false
        assertTrue(runCatching { repo.unsend("m1") }.isFailure)
        coVerify(exactly = 0) { messageDao.wipeUnsent(any(), any()) }
        coVerify(exactly = 0) { apiService.sendMessage(any()) }
    }

    @Test
    fun `an unsend still goes after its message was deleted here`() = runTest {
        stubSendableSession()
        // Unsent offline, then deleted (or its timer ran out) before the relay had the unsend.
        coEvery { messageDao.getById("gone") } returns null
        coEvery { messageDao.getPendingUnsends() } returns listOf(PendingUnsendEntity("gone", "peer", 0L))
        coEvery { messageDao.getFailedOutgoingSince(any()) } returns emptyList()
        val sent = mutableListOf<SendMessageRequest>()
        coEvery { apiService.sendMessage(capture(sent)) } returns SendMessageResponse("r1", 2_000L)
        assertEquals(false, repo.resendFailed())
        assertEquals(listOf("unsend:gone"), sent.map { it.clientMessageId })
        coVerify { messageDao.deletePendingUnsend("gone") }
    }

    @Test
    fun `an unsent message has the chat's notification brought up to date, counted as unread or not`() = runTest {
        // A notification can show a message the count doesn't cover (one that came as the chat was
        // being closed): the words of an unsent message mustn't stay in the shade either way.
        coEvery { messageDao.getById("m1") } returns received("m1")
        coEvery { messageDao.wipeReceivedUnsent("conv", "m1") } returns false
        receiveUnsend("m1")
        coVerify { messageDao.wipeReceivedUnsent("conv", "m1") }
        coVerify { notifications.refreshAfterUnsend("conv", "peer", any(), any()) }
    }

    @Test
    fun `an unsend for the open chat touches no notification`() = runTest {
        coEvery { messageDao.getById("m1") } returns received("m1")
        repo.setActiveConversation("conv")
        receiveUnsend("m1")
        coVerify(exactly = 0) { notifications.refreshAfterUnsend(any(), any(), any(), any()) }
    }

    @Test
    fun `after an unsend the chat counts no more unread than there are messages for it`() = runTest {
        // A count left too high (an unread message that disappeared stayed in it) is put right here.
        coEvery { messageDao.getById("m1") } returns received("m1")
        receiveUnsend("m1")
        coVerifyOrder {
            messageDao.wipeReceivedUnsent("conv", "m1")
            conversationDao.capUnreadToUnseen("conv")
        }
    }

    @Test
    fun `a request's count is capped after an unsend, like any chat's`() = runTest {
        // Since 0.7.49 a request doesn't count its "Wants to connect": its count is its messages,
        // and one left too high (a request from before) is put right here as anywhere else.
        coEvery { contactDao.getByUserId("peer") } returns pqcContact
        coEvery { conversationDao.getByContactId("peer") } returns conversation(false)
        coEvery { messageDao.getById("m1") } returns received("m1")
        coEvery { cryptoEngine.decrypt(any(), any()) } returns com.sotto.app.domain.model.UnsendPayload.encode("m1").toByteArray()
        coEvery { apiService.fetchPendingMessages() } returns listOf(chatDto("u1"))

        repo.fetchPendingAndWait()

        coVerify { messageDao.wipeReceivedUnsent("conv", "m1") }
        coVerify { conversationDao.capUnreadToUnseen("conv") }
        // Its notification is brought up to date as a request's: with nothing of theirs left, it
        // still says they want to connect, and doesn't go.
        val isRequest = io.mockk.slot<suspend () -> Boolean>()
        coVerify { notifications.refreshAfterUnsend("conv", "peer", any(), capture(isRequest)) }
        coEvery { conversationDao.getByIdOnce("conv") } returns conversation(false)
        assertTrue(isRequest.captured())
    }

    private fun conversation(approved: Boolean) = com.sotto.app.data.local.entity.ConversationEntity(
        id = "conv", contactId = "peer", contactDisplayName = "Peer", lastMessagePreview = null,
        lastMessageTimestamp = null, unreadCount = 0, isEncrypted = true, isApproved = approved,
    )

    private suspend fun receivePhoto(approved: Boolean, album: String? = null) {
        coEvery { mediaStore.save(any(), any()) } returns ByteArray(32)
        coEvery { contactDao.getByUserId("peer") } returns pqcContact
        coEvery { conversationDao.getByContactId("peer") } returns conversation(approved)
        val photo = com.sotto.app.domain.model.MessageMedia(com.sotto.app.domain.model.MediaKind.PHOTO, "image/jpeg", width = 4, height = 3, album = album)
        coEvery { cryptoEngine.decrypt(any(), any()) } returns
            com.sotto.app.domain.model.MediaPayload.encode(photo, byteArrayOf(9, 9, 9), "Titta").toByteArray()
        coEvery { apiService.fetchPendingMessages() } returns listOf(chatDto("p1"))
        repo.fetchPendingAndWait()
    }

    @Test
    fun `a photo in a message request is only noted, never stored`() = runTest {
        receivePhoto(approved = false)
        coVerify(exactly = 0) { mediaStore.save(any(), any()) }
        coVerify {
            messageDao.insert(match<MessageEntity> {
                it.id == "p1" && it.mediaKind == null && it.mediaKey == null &&
                    it.plaintext.startsWith("📷 A photo was sent before you accepted") && it.plaintext.endsWith("Titta")
            })
        }
    }

    @Test
    fun `once accepted, a photo arrives as a photo`() = runTest {
        receivePhoto(approved = true)
        coVerify { mediaStore.save("p1", byteArrayOf(9, 9, 9)) }
        coVerify { messageDao.insert(match<MessageEntity> { it.id == "p1" && it.mediaKind == "photo" && it.plaintext == "Titta" }) }
    }

    @Test
    fun `a photo of an album keeps its album`() = runTest {
        val album = com.sotto.app.domain.model.MediaPayload.newAlbumId()
        receivePhoto(approved = true, album = album)
        coVerify { messageDao.insert(match<MessageEntity> { it.id == "p1" && it.albumId == album }) }
    }

    @Test
    fun `an album's later photo shows the whole album and its caption in the chat list`() = runTest {
        val album = com.sotto.app.domain.model.MediaPayload.newAlbumId()
        // The first photo, with the caption, came already; this one has none.
        fun photo(id: String, caption: String, index: Int) = MessageEntity(
            id = id, conversationId = "conv", senderId = "peer", recipientId = "me", plaintext = caption,
            encryptedBody = ByteArray(0), nonce = ByteArray(0), timestamp = 1_000L + index, state = "DELIVERED", expiresAt = null,
            isOutgoing = false, mediaKind = "photo", albumId = album, albumIndex = index,
        )
        coEvery { messageDao.getAlbumRows("conv", album, "peer") } returns listOf(photo("p0", "Sjön", 0), photo("p1", "", 1))
        receivePhoto(approved = true, album = album)
        coVerify { conversationDao.updatePreview("conv", "📷 2 photos: Sjön", any(), any()) }
    }

    @Test
    fun `a photo on its own, or an album's first to arrive, reads as one photo`() = runTest {
        receivePhoto(approved = true)
        coVerify { conversationDao.updatePreview("conv", any(), any(), any()) }
        coVerify(exactly = 0) { conversationDao.updatePreview("conv", match { it.contains("photos") }, any(), any()) }
        coVerify(exactly = 0) { messageDao.getAlbumRows(any(), any(), any()) }
    }
}
