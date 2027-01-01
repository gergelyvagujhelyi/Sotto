package com.sotto.app.data.repository

import android.content.Context
import com.sotto.app.crypto.ContactKeyVerifier
import com.sotto.app.crypto.KeyManager
import com.sotto.app.crypto.PqcProvider
import com.sotto.app.crypto.SessionResetSender
import com.sotto.app.data.local.dao.BlockedUserDao
import com.sotto.app.data.local.dao.ContactDao
import com.sotto.app.data.local.dao.ConversationDao
import com.sotto.app.data.local.dao.MessageDao
import com.sotto.app.data.local.entity.ContactEntity
import com.sotto.app.data.local.entity.MessageEntity
import com.sotto.app.data.media.DirectLink
import com.sotto.app.data.media.FileDrop
import com.sotto.app.data.remote.ApiService
import com.sotto.app.data.remote.dto.AttachmentReserveResponse
import com.sotto.app.data.remote.dto.IceServerDto
import com.sotto.app.data.remote.dto.IceServersResponse
import com.sotto.app.data.remote.dto.PendingMessageDto
import com.sotto.app.domain.model.DirectPayload
import com.sotto.app.domain.model.FileUpdatePayload
import com.sotto.app.domain.model.MessageState
import com.sotto.app.domain.model.PrivacySettings
import com.sotto.app.domain.repository.CryptoEngine
import com.sotto.app.domain.repository.EncryptedEnvelope
import com.sotto.app.domain.repository.SettingsRepository
import com.sotto.app.domain.model.FilePayload
import com.sotto.app.notification.ChatNotificationManager
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.Collections

/**
 * Files offered phone to phone (ADR-29): whatever way the direct transfer fails, the file
 * still reaches the contact through the store, and a late word from their phone still counts.
 * Up to 0.7.31 a wait that ran out stopped the whole send, leaving "Sending directly…" forever.
 */
class DirectFileTransferTest {
    private val messageDao = mockk<MessageDao>(relaxed = true)
    private val conversationDao = mockk<ConversationDao>(relaxed = true)
    private val contactDao = mockk<ContactDao>(relaxed = true)
    private val apiService = mockk<ApiService>(relaxed = true)
    private val cryptoEngine = mockk<CryptoEngine>(relaxed = true)
    private val keyManager = mockk<KeyManager>(relaxed = true)
    private val pqcProvider = mockk<PqcProvider>(relaxed = true)
    private val blockedUserDao = mockk<BlockedUserDao>(relaxed = true)
    private val fileDrop = mockk<FileDrop>(relaxed = true)
    private val transfers = mockk<com.sotto.app.worker.FileTransfers>(relaxed = true)
    private val link = mockk<DirectLink>(relaxed = true)
    private val notifications = mockk<ChatNotificationManager>(relaxed = true)
    private val settings = mockk<SettingsRepository> {
        every { getPrivacySettings() } returns flowOf(PrivacySettings(directCalls = true))
    }
    private lateinit var repo: MessageRepositoryImpl

    /** What this phone sent, decrypted: the payloads handed to encryption, in order. */
    private val sent = Collections.synchronizedList(mutableListOf<String>())

    private val contact = ContactEntity(
        userId = "peer", displayName = "Astrid",
        publicIdentityKey = ByteArray(32) { 1 }, publicSigningKey = ByteArray(32) { 2 },
        pqcSigningKey = ByteArray(1952) { 3 },
        verified = true,
    )
    private val storeId = "0123456789abcdef0123456789abcdef"
    private val token = ReceiptManager.relayMessageId("me", "f1")

    /** Our file f1, its message about to go out offering it directly. */
    private val outgoing = MessageEntity(
        id = "f1", conversationId = "c", senderId = "me", recipientId = "peer",
        encryptedBody = ByteArray(0), nonce = ByteArray(0), plaintext = "", state = MessageState.SENDING.name,
        timestamp = 1, expiresAt = null, isOutgoing = true, mediaKind = "file", mediaState = "uploading",
        mediaKey = ByteArray(32), mediaMime = "application/pdf", mediaSize = 10,
    )

    /** A file offered to us directly, r1. */
    private val incoming = MessageEntity(
        id = "r1", conversationId = "c", senderId = "peer", recipientId = "me",
        encryptedBody = ByteArray(0), nonce = ByteArray(0), plaintext = "", state = MessageState.DELIVERED.name,
        timestamp = 1, expiresAt = null, isOutgoing = false, mediaKind = "file", mediaState = "direct",
        mediaKey = ByteArray(32), mediaSize = 10,
    )

    /** The rows as the database has them now; tests change them as the transfer goes on. */
    private val rows = java.util.concurrent.ConcurrentHashMap<String, MessageEntity>()

    @Before
    fun setUp() {
        mockkStatic(android.util.Base64::class)
        every { android.util.Base64.encodeToString(any(), any()) } answers {
            java.util.Base64.getEncoder().encodeToString(firstArg())
        }
        every { android.util.Base64.decode(any<String>(), any()) } answers {
            java.util.Base64.getDecoder().decode(firstArg<String>())
        }
        mockkStatic(android.util.Log::class)
        every { android.util.Log.w(any(), any<String>()) } returns 0
        every { android.util.Log.i(any(), any()) } returns 0
        every { android.util.Log.d(any(), any()) } returns 0

        every { keyManager.getUserId() } returns "me"
        every { keyManager.getPqcEncapsulationKey() } returns null
        every { keyManager.sign(any()) } returns ByteArray(64)
        coEvery { blockedUserDao.isBlocked(any()) } returns false
        coEvery { contactDao.getByUserId("peer") } returns contact
        coEvery { cryptoEngine.hasSendableSession(any()) } returns true
        coEvery { cryptoEngine.verify(any(), any(), any()) } returns true
        // Both signatures are required, on what this phone sends and what it receives.
        every { pqcProvider.verify(any(), any(), any()) } returns true
        every { pqcProvider.sign(any(), any()) } returns ByteArray(16) { 5 }
        every { keyManager.getMlDsaPrivateKey() } answers { ByteArray(32) { 7 } }
        coEvery { cryptoEngine.sessionInfo(any()) } returns null
        coEvery { cryptoEngine.encrypt(any(), any()) } answers {
            sent += String(secondArg<ByteArray>())
            EncryptedEnvelope(byteArrayOf(1, 2, 3), byteArrayOf(4, 5, 6))
        }

        coEvery { messageDao.getById(any()) } answers { rows[firstArg()] }
        coEvery { messageDao.setMediaState(any(), any()) } answers { setState(firstArg(), secondArg()) }
        coEvery { messageDao.setMediaStateUnlessReceived(any(), any()) } answers {
            if (rows[firstArg()]?.mediaState != "received") setState(firstArg(), secondArg())
        }
        coEvery { messageDao.updateStateAndTimestamp(any(), any(), any()) } answers {
            rows.computeIfPresent(firstArg()) { _, r -> r.copy(state = secondArg()) }
        }
        coEvery { messageDao.setAttachmentId(any(), any()) } answers {
            rows.computeIfPresent(firstArg()) { _, r -> r.copy(attachmentId = secondArg()) }
        }

        coEvery { apiService.fetchPendingMessages() } answers { takeInbox() }
        coEvery { cryptoEngine.decrypt(any(), any()) } answers {
            plaintexts.getValue(String(secondArg<EncryptedEnvelope>().ciphertext)).toByteArray()
        }
        coEvery { apiService.getIceServers() } returns IceServersResponse(listOf(IceServerDto("stun:stun.example:3478")))
        coEvery { apiService.reserveAttachment(any()) } returns AttachmentReserveResponse(id = storeId, uploadUrl = "https://store/up")
        every { fileDrop.newDirectLink(any()) } returns link
        every { fileDrop.newAutomaticLink(any()) } returns link
        // On Wi-Fi, and staying there.
        every { fileDrop.mayFetchByItself() } returns true
        coEvery { fileDrop.awaitLeftWifi() } coAnswers { awaitCancellation() }
        every { fileDrop.fileFor(any()) } returns File.createTempFile("sotto", ".bin").apply { deleteOnExit() }
        every { fileDrop.hasPartial(any()) } returns false
        coEvery { link.answer(any()) } returns "answer-sdp"
        coEvery { link.offer() } returns "offer-sdp"

        repo = MessageRepositoryImpl(
            messageDao = messageDao,
            conversationDao = conversationDao,
            contactDao = contactDao,
            apiService = apiService,
            cryptoEngine = cryptoEngine,
            keyManager = keyManager,
            pqcProvider = pqcProvider,
            sessionResetSender = mockk<SessionResetSender>(relaxed = true),
            notificationManager = notifications,
            keyVerifier = mockk<ContactKeyVerifier>(relaxed = true),
            settingsRepository = javax.inject.Provider { settings },
            blockedUserDao = blockedUserDao,
            contactNames = mockk<ContactNameStore>(relaxed = true),
            mediaStore = mockk(relaxed = true),
            fileDrop = fileDrop,
            transfers = transfers,
            context = mockk<Context>(relaxed = true),
            groups = javax.inject.Provider { mockk<GroupRepositoryImpl>(relaxed = true) },
            resend = mockk(relaxed = true),
            backgroundOffers = mockk(relaxed = true),
            receiveRetries = ReceiveRetries.inMemory(),
            deliveryLog = mockk(relaxed = true),
            calls = javax.inject.Provider { mockk(relaxed = true) },
            arrivals = ArrivalTurn(),
        )
    }

    @After
    fun tearDown() = unmockkAll()

    private fun setState(id: String, state: String) {
        rows.computeIfPresent(id) { _, r -> r.copy(mediaState = state) }
    }

    private fun b64(bytes: ByteArray) = java.util.Base64.getEncoder().encodeToString(bytes)

    /** Messages waiting on the relay for this phone; each one's body names its plaintext. */
    private val inbox = mutableListOf<String>()
    private val plaintexts = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** [plaintext] arriving from the contact through the relay, as message [id]. */
    private suspend fun receive(id: String, plaintext: String) {
        plaintexts[id] = plaintext
        synchronized(inbox) { inbox += id }
        repo.fetchPendingAndWait()
    }

    private fun takeInbox(): List<PendingMessageDto> = synchronized(inbox) {
        inbox.map { id ->
            PendingMessageDto(
                messageId = id, senderId = "peer",
                encryptedBody = b64(id.toByteArray()), nonce = b64("""{"dh":"x"}""".toByteArray()),
                signature = b64(ByteArray(64)), pqcSignature = b64(ByteArray(8)), timestamp = 1_000L,
            )
        }.also { inbox.clear() }
    }

    /** A wait inside the direct link that runs out, as the real one does (withTimeout). */
    private suspend fun waitThatRunsOut(ms: Long): Nothing = withTimeout(ms) { awaitCancellation() }

    /** The store fallback happened: uploaded, and the contact told where it is. */
    private fun assertWentToStore() {
        coVerify { apiService.reserveAttachment(any()) }
        assertTrue("the contact hears where the file is: $sent", sent.any { it == FileUpdatePayload.encode(token, storeId) })
        assertEquals("sent", rows["f1"]?.mediaState)
    }

    /** Starts sending f1 and hands its message the contact's OFFER, as their phone would. */
    private suspend fun TestScope.sendUntilOffered(): kotlinx.coroutines.Job {
        rows["f1"] = outgoing
        val job = launch { repo.finishSend("f1") }
        runCurrent()
        assertEquals("direct", rows["f1"]?.mediaState)
        receive("o1", DirectPayload.encode(token, DirectPayload.Kind.OFFER, "offer-sdp"))
        return job
    }

    // ── A video compressed first ────────────────────────────────────────────

    private fun queuedVideo() {
        rows["f1"] = outgoing.copy(mediaKey = ByteArray(32), mediaName = "v.mp4", mediaSize = 5)
        var waiting = true
        every { fileDrop.isUncompressed("f1") } answers { waiting }
        every { fileDrop.forgetVideo("f1") } answers { waiting = false }
        coEvery { messageDao.setCompressed(any(), any(), any()) } answers {
            rows.computeIfPresent(firstArg()) { _, r -> r.copy(mediaSize = secondArg(), expiresAt = thirdArg()) }
        }
    }

    @Test
    fun `a video is compressed before its message goes, which tells its real size`() = runTest {
        queuedVideo()
        coEvery { fileDrop.compressQueued("f1", any(), any()) } answers {
            assertTrue("nothing went yet: $sent", sent.isEmpty())
            4321L
        }

        launch { repo.finishSend("f1") }
        advanceUntilIdle()

        assertEquals(4321L, rows["f1"]?.mediaSize)
        assertTrue("$sent", sent.any { "4321" in it })
        verify { fileDrop.forgetVideo("f1") }
    }

    @Test
    fun `a video that couldn't be compressed isn't sent, and can be tried again`() = runTest {
        queuedVideo()
        coEvery { fileDrop.compressQueued(any(), any(), any()) } throws
            com.sotto.app.data.media.VideoNotCompressedException(java.io.IOException("no encoder"), again = true)

        assertTrue(runCatching { repo.finishSend("f1") }.exceptionOrNull() is com.sotto.app.data.media.VideoNotCompressedException)

        assertTrue("$sent", sent.isEmpty())
        verify(exactly = 0) { fileDrop.forgetVideo(any()) }
    }

    @Test
    fun `a video whose message is deleted while it's compressed isn't sent`() = runTest {
        queuedVideo()
        coEvery { fileDrop.compressQueued(any(), any(), any()) } answers {
            rows.remove("f1")
            4321L
        }

        repo.finishSend("f1")

        assertTrue("$sent", sent.isEmpty())
        coVerify(exactly = 0) { apiService.reserveAttachment(any()) }
        verify { fileDrop.forgetVideo("f1") }
    }

    @Test
    fun `cancelled while it's compressed, a video's message is gone, and nothing went out`() = runTest {
        queuedVideo()
        coEvery { messageDao.delete("f1") } answers { rows.remove("f1") }
        coEvery { fileDrop.compressQueued(any(), any(), any()) } coAnswers { awaitCancellation() }
        val job = launch { runCatching { repo.finishSend("f1") } }
        runCurrent()

        repo.cancelSend("f1")
        advanceUntilIdle()

        assertTrue(job.isCompleted)
        assertEquals(null, rows["f1"])
        assertTrue("$sent", sent.isEmpty())
        verify { transfers.cancelUpload("f1") }
        verify { fileDrop.forgetVideo("f1") }
    }

    @Test
    fun `a video whose chat is deleted stops being compressed`() = runTest {
        queuedVideo()
        coEvery { fileDrop.compressQueued(any(), any(), any()) } coAnswers { awaitCancellation() }
        val job = launch { assertFalse(repo.compressVideo("f1")) }
        runCurrent()
        assertFalse(job.isCompleted)

        rows.remove("f1")
        advanceUntilIdle()

        assertTrue("it ended, it wasn't stopped", job.isCompleted && !job.isCancelled)
        verify { fileDrop.forgetVideo("f1") }
    }

    @Test
    fun `a video for someone blocked while it's compressed doesn't go, and can be tried again`() = runTest {
        queuedVideo()
        coEvery { messageDao.updateState(any(), any()) } answers { rows.computeIfPresent(firstArg()) { _, r -> r.copy(state = secondArg()) } }
        coEvery { fileDrop.compressQueued(any(), any(), any()) } coAnswers { awaitCancellation() }
        val job = launch { repo.finishSend("f1") }
        runCurrent()

        coEvery { blockedUserDao.isBlocked("peer") } returns true
        advanceUntilIdle()

        assertTrue(job.isCompleted && !job.isCancelled)
        assertEquals("FAILED", rows["f1"]?.state)
        assertTrue("$sent", sent.isEmpty())
        verify(exactly = 0) { fileDrop.forgetVideo(any()) }
    }

    @Test
    fun `a video that failed uncompressed still disappears, and unsending it tells nobody`() = runTest {
        queuedVideo()
        every { settings.getPrivacySettings() } returns
            flowOf(PrivacySettings(disappearingMessagesDefault = com.sotto.app.domain.model.DisappearingDuration.entries.first { it.millis != null }))
        coEvery { messageDao.updateState(any(), any()) } answers { rows.computeIfPresent(firstArg()) { _, r -> r.copy(state = secondArg()) } }
        coEvery { messageDao.setExpiresAt(any(), any()) } answers { rows.computeIfPresent(firstArg()) { _, r -> r.copy(expiresAt = secondArg()) } }
        coEvery { messageDao.delete("f1") } answers { rows.remove("f1") }

        repo.markSendFailed("f1")
        assertEquals("FAILED", rows["f1"]?.state)
        assertTrue(rows["f1"]?.expiresAt != null)
        verify { fileDrop.forgetTries("f1") }

        repo.unsend("f1")
        assertEquals(null, rows["f1"])
        assertTrue("$sent", sent.isEmpty())
        coVerify(exactly = 0) { messageDao.claimUnsend(any(), any(), any(), any()) }
    }

    @Test
    fun `cancelled as its receipt comes, a file is still unsent`() = runTest {
        rows["f1"] = outgoing.copy(state = "SENT", mediaState = "direct")
        coEvery { messageDao.claimUnsend("f1", any(), any(), any()) } answers {
            if (secondArg<String>() == "SENT") {
                rows["f1"] = rows.getValue("f1").copy(state = "DELIVERED")
                false
            } else {
                rows["f1"] = rows.getValue("f1").copy(state = "UNSENDING")
                true
            }
        }

        repo.cancelSend("f1")

        coVerify { messageDao.claimUnsend("f1", "DELIVERED", "peer", any()) }
        verify(exactly = 0) { transfers.upload(any()) }
    }

    @Test
    fun `a cancel that can't unsend lets the file go on`() = runTest {
        rows["f1"] = outgoing.copy(state = "SENT", mediaState = "direct")
        coEvery { messageDao.claimUnsend(any(), any(), any(), any()) } returns false
        // As a job that starts at once: it mustn't be turned away as one being cancelled.
        var ran: Boolean? = null
        every { transfers.upload("f1") } answers {
            kotlinx.coroutines.runBlocking { repo.finishSend("f1") }
            ran = sent.any { it == FileUpdatePayload.encode(token, storeId) }
        }

        assertTrue(runCatching { repo.cancelSend("f1") }.isFailure)

        assertEquals(true, ran)
    }

    private fun states() {
        coEvery { messageDao.claimState(any(), any(), any()) } answers {
            val row = rows[firstArg()]
            if (row?.state == secondArg<String>()) { rows[row.id] = row.copy(state = thirdArg()); 1 } else 0
        }
        coEvery { messageDao.claimUnsend("f1", any(), any(), any()) } answers {
            rows["f1"] = rows.getValue("f1").copy(state = "UNSENDING")
            true
        }
        every { settings.getPrivacySettings() } returns flowOf(PrivacySettings(directCalls = false))
    }

    @Test
    fun `an upload the user cancelled ends quietly, whatever it ends with`() = runTest {
        rows["f1"] = outgoing
        states()
        coEvery { fileDrop.upload(any(), any()) } coAnswers {
            try { awaitCancellation() } catch (_: kotlinx.coroutines.CancellationException) { throw java.io.IOException("Socket closed") }
        }
        var ended: Result<Unit>? = null
        launch { ended = runCatching { repo.finishSend("f1") } }
        runCurrent()

        repo.cancelSend("f1")
        advanceUntilIdle()

        assertTrue("$ended", ended?.isSuccess == true)
        assertEquals("UNSENT", rows["f1"]?.state)
    }

    @Test
    fun `a connection closed under an upload is a failure, not the user's cancel`() = runTest {
        rows["f1"] = outgoing
        states()
        coEvery { fileDrop.upload(any(), any()) } throws kotlinx.coroutines.CancellationException("Client closed")

        assertTrue(runCatching { repo.finishSend("f1") }.exceptionOrNull() is kotlinx.coroutines.CancellationException)
    }

    @Test
    fun `a file not out yet is being sent again when cancelling fails`() = runTest {
        rows["f1"] = outgoing
        states()
        coEvery { messageDao.claimUnsend("f1", any(), any(), any()) } throws java.io.IOException("disk")

        assertTrue(runCatching { repo.cancelSend("f1") }.isFailure)

        assertEquals("SENDING", rows["f1"]?.state)
        verify { transfers.upload("f1") }
    }

    @Test
    fun `someone blocked while their file goes up isn't sent its message`() = runTest {
        rows["f1"] = outgoing
        every { settings.getPrivacySettings() } returns flowOf(PrivacySettings(directCalls = false))
        coEvery { messageDao.updateState(any(), any()) } answers { rows.computeIfPresent(firstArg()) { _, r -> r.copy(state = secondArg()) } }
        coEvery { fileDrop.upload(any(), any()) } answers { coEvery { blockedUserDao.isBlocked("peer") } returns true }

        repo.finishSend("f1")

        assertEquals("FAILED", rows["f1"]?.state)
        assertTrue("$sent", sent.isEmpty())
    }

    @Test
    fun `a job that starts while its message is being cancelled does nothing`() = runTest {
        queuedVideo()
        coEvery { messageDao.delete("f1") } answers {
            // The job gets going in the middle of it.
            kotlinx.coroutines.runBlocking { repo.finishSend("f1") }
            rows.remove("f1")
        }

        repo.cancelSend("f1")

        coVerify(exactly = 0) { fileDrop.compressQueued(any(), any(), any()) }
        assertTrue("$sent", sent.isEmpty())
        assertEquals(null, rows["f1"])
    }

    @Test
    fun `cancelled once its message is out, a file is unsent and goes nowhere`() = runTest {
        coEvery { messageDao.claimState(any(), any(), any()) } answers {
            val row = rows[firstArg()]
            if (row?.state == secondArg<String>()) { rows[row.id] = row.copy(state = thirdArg()); 1 } else 0
        }
        coEvery { messageDao.claimUnsend("f1", any(), any(), any()) } answers {
            rows["f1"] = rows.getValue("f1").copy(state = "UNSENDING")
            true
        }
        val opening = kotlinx.coroutines.CompletableDeferred<Unit>()
        coEvery { link.awaitOpen(any()) } coAnswers { opening.complete(Unit); awaitCancellation() }
        val job = sendUntilOffered()
        // Cancelling runs on another thread: without this it may come before there is a link to close.
        opening.await()

        repo.cancelSend("f1")
        advanceUntilIdle()

        assertTrue(job.isCompleted)
        coVerify { messageDao.claimUnsend("f1", any(), "peer", any()) }
        coVerify(exactly = 0) { apiService.reserveAttachment(any()) }
        coVerify(exactly = 0) { fileDrop.sendDirect(any(), any()) }
        verify { link.close() }
    }

    // ── The sender ──────────────────────────────────────────────────────────

    @Test
    fun `a direct connection that never opens sends the file through the store`() = runTest {
        coEvery { link.awaitOpen(any()) } coAnswers { waitThatRunsOut(firstArg()) }

        val job = sendUntilOffered()
        advanceUntilIdle()

        assertTrue("the send finished, it wasn't stopped", job.isCompleted && !job.isCancelled)
        assertWentToStore()
        verify { link.close() }
    }

    @Test
    fun `a contact whose DONE doesn't come in time gets the file through the store`() = runTest {
        val job = sendUntilOffered()
        advanceUntilIdle()

        assertTrue(job.isCompleted && !job.isCancelled)
        coVerify { fileDrop.sendDirect("f1", link) }
        assertWentToStore()
    }

    @Test
    fun `a send stopped for real stays stopped, for its job to run again`() = runTest {
        coEvery { link.awaitOpen(any()) } coAnswers { awaitCancellation() }

        val job = sendUntilOffered()
        runCurrent()
        job.cancel()
        advanceUntilIdle()

        assertTrue(job.isCancelled)
        coVerify(exactly = 0) { apiService.reserveAttachment(any()) }
        assertEquals("direct", rows["f1"]?.mediaState)
    }

    @Test
    fun `a DONE in time marks the file delivered, with nothing uploaded`() = runTest {
        coEvery { fileDrop.sendDirect("f1", link) } coAnswers {
            receive("d1", DirectPayload.encode(token, DirectPayload.Kind.DONE))
        }

        val job = sendUntilOffered()
        advanceUntilIdle()

        assertTrue(job.isCompleted && !job.isCancelled)
        assertEquals("received", rows["f1"]?.mediaState)
        coVerify(exactly = 0) { apiService.reserveAttachment(any()) }
    }

    // ── Late words from the contact ─────────────────────────────────────────

    @Test
    fun `a DONE that comes after the wait ran out still marks the file delivered`() = runTest {
        rows["f1"] = outgoing.copy(state = MessageState.DELIVERED.name, mediaState = "sent", attachmentId = storeId)
        coEvery { messageDao.getOutgoingFilesNotReceived("peer") } returns listOf("other", "f1")

        receive("d1", DirectPayload.encode(token, DirectPayload.Kind.DONE))

        assertEquals("received", rows["f1"]?.mediaState)
        coVerify(exactly = 0) { messageDao.setMediaState("other", any()) }
        // An upload to the store that may have started meanwhile is stopped.
        verify { transfers.cancelUpload("f1") }
        verify(exactly = 0) { transfers.cancelUpload("other") }
    }

    @Test
    fun `a DONE that comes while the fallback uploads wins, so the store copy is deleted, not announced`() = runTest {
        rows["f1"] = outgoing.copy(state = MessageState.DELIVERED.name, mediaState = "direct")
        coEvery { messageDao.getOutgoingFilesNotReceived("peer") } returns listOf("f1")
        coEvery { fileDrop.upload(any(), any()) } coAnswers {
            receive("d1", DirectPayload.encode(token, DirectPayload.Kind.DONE))
        }

        repo.finishSend("f1")

        assertEquals("received", rows["f1"]?.mediaState)
        coVerify { apiService.deleteAttachment(storeId) }
        assertEquals("the row doesn't keep the deleted copy's id", null, rows["f1"]?.attachmentId)
        assertTrue("the contact isn't sent to the store: $sent", sent.none { it == FileUpdatePayload.encode(token, storeId) })
    }

    @Test
    fun `a late NO for a file no job is taking starts its upload, once`() = runTest {
        rows["f1"] = outgoing.copy(state = MessageState.DELIVERED.name, mediaState = "direct")
        coEvery { messageDao.getOutgoingFilesNotReceived("peer") } returns listOf("f1")
        every { transfers.isQueued("f1", true) } returns false

        receive("n1", DirectPayload.encode(token, DirectPayload.Kind.NO))
        verify(exactly = 1) { transfers.upload("f1") }

        every { transfers.isQueued("f1", true) } returns true
        receive("n2", DirectPayload.encode(token, DirectPayload.Kind.NO))
        verify(exactly = 1) { transfers.upload("f1") }
    }

    // ── The receiver ────────────────────────────────────────────────────────

    @Test
    fun `a receiver whose answer doesn't come says NO and ends normally`() = runTest {
        rows["r1"] = incoming

        repo.receiveDirect("r1") // no ANSWER ever comes

        assertTrue("the sender hears NO: $sent", sent.contains(DirectPayload.encode("r1", DirectPayload.Kind.NO)))
        verify { link.close() }
    }

    @Test
    fun `a receiver whose connection never opens says NO`() = runTest {
        rows["r1"] = incoming
        coEvery { link.awaitOpen(any()) } coAnswers { waitThatRunsOut(firstArg()) }
        coEvery { link.offer() } coAnswers {
            backgroundScope.launch { receive("a1", DirectPayload.encode("r1", DirectPayload.Kind.ANSWER, "answer-sdp")) }
            "offer-sdp"
        }

        repo.receiveDirect("r1")

        coVerify { link.acceptAnswer("answer-sdp") }
        assertTrue(sent.contains(DirectPayload.encode("r1", DirectPayload.Kind.NO)))
        coVerify(exactly = 0) { fileDrop.receiveDirect(any(), any(), any(), any(), any()) }
    }

    /** An OFFER or ANSWER has this phone's addresses in it (#154). */
    @Test
    fun `someone blocked while the receiver gets ready gets no offer, nor any other word`() = runTest {
        rows["r1"] = incoming
        coEvery { link.offer() } coAnswers {
            coEvery { blockedUserDao.isBlocked("peer") } returns true
            "offer-sdp"
        }

        repo.receiveDirect("r1")

        assertEquals(emptyList<String>(), sent)
        assertEquals("gone", rows["r1"]?.mediaState)
        verify { link.close() }
    }

    @Test
    fun `someone blocked before the receiver starts isn't connected to`() = runTest {
        rows["r1"] = incoming
        coEvery { blockedUserDao.isBlocked("peer") } returns true

        repo.receiveDirect("r1")

        assertEquals(emptyList<String>(), sent)
        assertEquals("gone", rows["r1"]?.mediaState)
        verify(exactly = 0) { fileDrop.newAutomaticLink(any()) }
    }

    @Test
    fun `someone blocked while our file is offered to them gets no answer`() = runTest {
        coEvery { link.answer(any()) } coAnswers {
            coEvery { blockedUserDao.isBlocked("peer") } returns true
            "answer-sdp"
        }

        val job = sendUntilOffered()
        advanceUntilIdle()

        assertTrue(job.isCompleted && !job.isCancelled)
        coVerify { link.answer("offer-sdp") }
        assertFalse(sent.any { "answer-sdp" in it })
        verify { link.close() }
    }

    @Test
    fun `someone blocked before their offer is taken isn't connected to`() = runTest {
        coEvery { apiService.getIceServers() } coAnswers {
            coEvery { blockedUserDao.isBlocked("peer") } returns true
            IceServersResponse(listOf(IceServerDto("stun:stun.example:3478")))
        }

        val job = sendUntilOffered()
        advanceUntilIdle()

        assertTrue(job.isCompleted && !job.isCancelled)
        verify(exactly = 0) { fileDrop.newDirectLink(any()) }
    }

    @Test
    fun `someone blocked while their answer is awaited isn't connected to`() = runTest {
        rows["r1"] = incoming
        coEvery { link.offer() } coAnswers {
            backgroundScope.launch {
                receive("a1", DirectPayload.encode("r1", DirectPayload.Kind.ANSWER, "answer-sdp"))
                coEvery { blockedUserDao.isBlocked("peer") } returns true
            }
            "offer-sdp"
        }

        repo.receiveDirect("r1")

        coVerify(exactly = 0) { link.acceptAnswer(any()) }
        assertEquals("gone", rows["r1"]?.mediaState)
        assertFalse(sent.contains(DirectPayload.encode("r1", DirectPayload.Kind.NO)))
    }

    @Test
    fun `someone blocked while their answer is awaited hears no NO when it doesn't come`() = runTest {
        rows["r1"] = incoming
        coEvery { link.offer() } coAnswers {
            backgroundScope.launch {
                kotlinx.coroutines.delay(1_000)
                coEvery { blockedUserDao.isBlocked("peer") } returns true
            }
            "offer-sdp"
        }

        repo.receiveDirect("r1")

        assertEquals("gone", rows["r1"]?.mediaState)
        assertFalse(sent.contains(DirectPayload.encode("r1", DirectPayload.Kind.NO)))
    }

    /** The contact's phone answers the OFFER, so r1 starts coming. */
    private fun TestScope.theContactAnswers() {
        coEvery { link.offer() } coAnswers {
            backgroundScope.launch { receive("a1", DirectPayload.encode("r1", DirectPayload.Kind.ANSWER, "answer-sdp")) }
            "offer-sdp"
        }
    }

    @Test
    fun `a file that comes on Wi-Fi is kept, and the sender hears DONE`() = runTest {
        rows["r1"] = incoming
        theContactAnswers()

        repo.receiveDirect("r1")

        assertEquals("ready", rows["r1"]?.mediaState)
        assertTrue(sent.contains(DirectPayload.encode("r1", DirectPayload.Kind.DONE)))
        verify(exactly = 0) { fileDrop.newDirectLink(any()) } // that one may use mobile data
    }

    @Test
    fun `a file that came in full stays, also when its sender was blocked meanwhile and the DONE fails`() = runTest {
        rows["r1"] = incoming
        theContactAnswers()
        coEvery { fileDrop.receiveDirect(any(), any(), any(), any(), any()) } coAnswers {
            coEvery { blockedUserDao.isBlocked("peer") } returns true
            coEvery { apiService.sendMessage(any()) } throws java.io.IOException("offline")
        }

        repo.receiveDirect("r1")

        assertTrue(sent.contains(DirectPayload.encode("r1", DirectPayload.Kind.DONE)))
        assertEquals("ready", rows["r1"]?.mediaState)
    }

    @Test
    fun `leaving Wi-Fi stops a file on its way, and the sender hears NO`() = runTest {
        rows["r1"] = incoming
        theContactAnswers()
        var stopped = false
        coEvery { fileDrop.receiveDirect(any(), any(), any(), any(), any()) } coAnswers {
            try { awaitCancellation() } finally { stopped = true }
        }
        coEvery { fileDrop.awaitLeftWifi() } coAnswers { kotlinx.coroutines.delay(5_000) }

        repo.receiveDirect("r1") // ends normally: its job isn't run again on mobile data

        assertTrue(stopped)
        assertTrue("the sender hears NO: $sent", sent.contains(DirectPayload.encode("r1", DirectPayload.Kind.NO)))
        assertTrue(sent.none { it == DirectPayload.encode("r1", DirectPayload.Kind.DONE) })
        assertEquals("direct", rows["r1"]?.mediaState) // until the sender says it is in the store
        verify { link.close() }
    }

    @Test
    fun `leaving Wi-Fi while a file that is all here is checked doesn't lose it`() = runTest {
        rows["r1"] = incoming
        theContactAnswers()
        coEvery { fileDrop.receiveDirect(any(), any(), any(), any(), any()) } coAnswers {
            arg<() -> Unit>(4)()
            kotlinx.coroutines.delay(10_000)
        }
        coEvery { fileDrop.awaitLeftWifi() } coAnswers { kotlinx.coroutines.delay(5_000) }

        repo.receiveDirect("r1")

        assertEquals("ready", rows["r1"]?.mediaState)
        assertTrue(sent.contains(DirectPayload.encode("r1", DirectPayload.Kind.DONE)))
    }

    @Test
    fun `a file that came in full before its job was stopped is kept when the job runs again, on any network`() = runTest {
        rows["r1"] = incoming
        coEvery { fileDrop.finishArrived("r1", any(), any()) } returns true
        every { fileDrop.mayFetchByItself() } returns false

        repo.receiveDirect("r1")

        assertEquals("ready", rows["r1"]?.mediaState)
        assertEquals(listOf(DirectPayload.encode("r1", DirectPayload.Kind.DONE)), sent.toList())
    }

    @Test
    fun `a file still waiting its turn when the phone leaves Wi-Fi never starts`() = runTest {
        rows["r1"] = incoming
        every { fileDrop.mayFetchByItself() } returns false

        repo.receiveDirect("r1")

        assertEquals(listOf(DirectPayload.encode("r1", DirectPayload.Kind.NO)), sent.toList())
        verify(exactly = 0) { fileDrop.newAutomaticLink(any()) }
    }

    @Test
    fun `once in the store, a file that was stopped waits for a tap`() = runTest {
        rows["r1"] = incoming

        receive("u1", FileUpdatePayload.encode("r1", storeId))

        assertEquals("remote", rows["r1"]?.mediaState)
        verify(exactly = 0) { transfers.download(any()) }
    }

    @Test
    fun `a store copy of a file that already came directly is deleted, and the sender hears we have it`() = runTest {
        rows["r1"] = incoming.copy(mediaState = "ready")

        receive("u1", FileUpdatePayload.encode("r1", storeId))

        coVerify { apiService.deleteAttachment(storeId) }
        assertTrue(sent.contains(FileUpdatePayload.encodeGot("r1")))
        assertEquals("ready", rows["r1"]?.mediaState)
    }

    // ── A GIF from the store, which nobody tapped ───────────────────────────

    private fun gif() = incoming.copy(id = "g1", mediaKind = "photo", mediaState = "downloading", attachmentId = storeId, hdKey = ByteArray(32))

    @Test
    fun `a GIF coming by itself waits for a tap when an attempt starts off Wi-Fi`() = runTest {
        rows["g1"] = gif()
        every { fileDrop.hasFile(any()) } returns false
        every { fileDrop.mayFetchByItself() } returns false

        repo.downloadFile("g1", automatic = true)

        assertEquals("remote", rows["g1"]?.mediaState)
        coVerify(exactly = 0) { apiService.attachmentDownload(any()) }
    }

    @Test
    fun `a download asked for while the one before is ending is queued once that has ended`() = runTest {
        rows["r1"] = incoming.copy(mediaState = "remote", attachmentId = storeId)
        coEvery { conversationDao.getByContactId("peer") } returns com.sotto.app.data.local.entity.ConversationEntity(
            id = "c", contactId = "peer", contactDisplayName = "Astrid", lastMessagePreview = null,
            lastMessageTimestamp = null, unreadCount = 0, isEncrypted = true, isApproved = true,
        )
        var ending = 3
        every { transfers.isQueued("r1", false) } answers { ending-- > 0 }
        var endingWhenQueued = Int.MAX_VALUE
        every { transfers.download("r1", any()) } answers { endingWhenQueued = ending }

        // Real time: the wait looks at the job off the test's own clock.
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { repo.requestDownload("r1") }

        assertTrue("queued only after the job had ended", endingWhenQueued < 0)
        assertEquals("downloading", rows["r1"]?.mediaState)
    }

    @Test
    fun `a tapped GIF comes on any network`() = runTest {
        rows["g1"] = gif()
        every { fileDrop.hasFile(any()) } returns false
        every { fileDrop.mayFetchByItself() } returns false
        coEvery { apiService.attachmentDownload(storeId) } returns null // gone, which is enough to see it was asked for

        repo.downloadFile("g1", automatic = false)

        coVerify { apiService.attachmentDownload(storeId) }
        assertEquals("gone", rows["g1"]?.mediaState)
    }

    // ── After a restart ─────────────────────────────────────────────────────

    @Test
    fun `at startup a file no job is taking goes to the store, or shows as not sent if it's gone`() = runTest {
        val stuck = outgoing.copy(id = "s1", state = MessageState.DELIVERED.name, mediaState = "direct")
        val owned = stuck.copy(id = "s2")
        val lost = stuck.copy(id = "s3")
        listOf(stuck, owned, lost).forEach { rows[it.id] = it }
        coEvery { messageDao.getSendingMessages() } returns emptyList()
        coEvery { messageDao.getDownloadingMessages() } returns emptyList()
        coEvery { messageDao.getSendingGroupMessages() } returns emptyList()
        coEvery { messageDao.getOutgoingFilesUnderway() } returns listOf(stuck, owned, lost)
        every { transfers.isQueued(any(), true) } returns false
        every { transfers.isQueued("s2", true) } returns true
        every { fileDrop.hasFile(any()) } returns true
        every { fileDrop.hasFile("s3") } returns false

        repo.failInterruptedSends()

        verify { transfers.upload("s1") }
        verify(exactly = 0) { transfers.upload("s2") }
        verify(exactly = 0) { transfers.upload("s3") }
        assertEquals("unsent", rows["s3"]?.mediaState)
        assertEquals("direct", rows["s2"]?.mediaState)
        // The message itself stays as it was: only the file is marked.
        coVerify(exactly = 0) { messageDao.updateState(any(), any()) }
    }

    @Test
    fun `a file offered directly is answered even when its notification fails`() = runTest {
        coEvery { conversationDao.getByContactId("peer") } returns com.sotto.app.data.local.entity.ConversationEntity(
            id = "c", contactId = "peer", contactDisplayName = "Astrid", lastMessagePreview = null,
            lastMessageTimestamp = null, unreadCount = 0, isEncrypted = true, isApproved = true,
        )
        coEvery { messageDao.insert(any()) } answers { rows[firstArg<MessageEntity>().id] = firstArg() }
        // Not on Wi-Fi: the answer is NO, so the sender puts it in the store at once.
        coEvery { fileDrop.mayFetchByItself() } returns false
        coEvery { notifications.showMessageNotification(any(), any(), any(), any(), any(), any(), any()) } throws IllegalStateException("no notification service")

        runCatching { receive("r9", FilePayload.encode("", ByteArray(32), "Kvitto.pdf", "application/pdf", 10, "", direct = true)) }

        assertEquals("direct", rows["r9"]?.mediaState)
        // Stored, so it won't come again: without the answer the sender would wait on "Sending directly…".
        assertTrue("the sender hears NO: $sent", sent.contains(DirectPayload.encode("r9", DirectPayload.Kind.NO)))
    }
}
