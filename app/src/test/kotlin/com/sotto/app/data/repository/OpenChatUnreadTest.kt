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
import com.sotto.app.data.local.entity.ConversationEntity
import com.sotto.app.data.remote.ApiService
import com.sotto.app.data.remote.dto.PendingMessageDto
import com.sotto.app.domain.repository.CryptoEngine
import com.sotto.app.notification.ChatNotificationManager
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * A chat opened or closed just as a message comes in (#119). Opening a chat marks it open at once
 * and clears its count a moment later; a received message is asked "is its chat open?" and is
 * counted a moment later. A step of one between the two steps of the other left the count one off.
 */
class OpenChatUnreadTest {
    private val conversationDao = mockk<ConversationDao>(relaxed = true)
    private val contactDao = mockk<ContactDao>(relaxed = true)
    private val apiService = mockk<ApiService>(relaxed = true)
    private val cryptoEngine = mockk<CryptoEngine>(relaxed = true)
    private val keyManager = mockk<KeyManager>(relaxed = true)
    private val pqcProvider = mockk<PqcProvider>(relaxed = true)
    private val notifications = mockk<ChatNotificationManager>(relaxed = true)
    private val messageDao = mockk<MessageDao>(relaxed = true) { coEvery { getById(any()) } returns null }
    /** The turn a request being accepted takes too (ConversationRepositoryImpl). */
    private val arrivals = ArrivalTurn()
    private lateinit var repo: MessageRepositoryImpl

    /** The chat's unread count, as the database holds it. */
    private var unread = 0

    private val astrid = ContactEntity(
        userId = "peer", displayName = "Astrid",
        publicIdentityKey = ByteArray(32) { 1 }, publicSigningKey = ByteArray(32) { 2 },
        pqcSigningKey = ByteArray(1952) { 3 },
    )
    private val chat = ConversationEntity(
        id = "conv", contactId = "peer", contactDisplayName = "Astrid", lastMessagePreview = null,
        lastMessageTimestamp = null, unreadCount = 0, isEncrypted = true,
    )

    private fun b64(bytes: ByteArray) = java.util.Base64.getEncoder().encodeToString(bytes)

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
        every { keyManager.getLastControlTimestamp(any()) } returns 0L
        coEvery { cryptoEngine.verify(any(), any(), any()) } returns true
        every { pqcProvider.verify(any(), any(), any()) } returns true
        coEvery { cryptoEngine.sessionInfo(any()) } returns null
        coEvery { contactDao.getByUserId("peer") } returns astrid
        coEvery { conversationDao.getByContactId("peer") } returns chat
        coEvery { conversationDao.updatePreview("conv", any(), any(), any()) } answers { unread += arg<Int>(3) }
        coEvery { conversationDao.clearUnread("conv") } answers { unread = 0 }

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
            settingsRepository = javax.inject.Provider { throw IllegalStateException("no settings in this test") },
            blockedUserDao = mockk<BlockedUserDao>(relaxed = true) { coEvery { isBlocked(any()) } returns false },
            contactNames = mockk<ContactNameStore>(relaxed = true),
            mediaStore = mockk<com.sotto.app.data.media.MediaStore>(relaxed = true),
            fileDrop = mockk<com.sotto.app.data.media.FileDrop>(relaxed = true),
            transfers = mockk<com.sotto.app.worker.FileTransfers>(relaxed = true),
            context = mockk<Context>(relaxed = true),
            groups = javax.inject.Provider { mockk<GroupRepositoryImpl>(relaxed = true) },
            resend = mockk<com.sotto.app.worker.ResendScheduler>(relaxed = true),
            backgroundOffers = mockk<com.sotto.app.connection.BackgroundOfferStore>(relaxed = true),
            receiveRetries = ReceiveRetries.inMemory(),
            deliveryLog = mockk<com.sotto.app.connection.DeliveryLog>(relaxed = true),
            calls = javax.inject.Provider { mockk(relaxed = true) },
            arrivals = arrivals,
        )
    }

    @After
    fun tearDown() = unmockkAll()

    /** Astrid's message [text] comes in. */
    private suspend fun receive(text: String) {
        coEvery { cryptoEngine.decrypt(any(), any()) } returns text.toByteArray()
        coEvery { apiService.fetchPendingMessages() } returns listOf(
            PendingMessageDto(
                messageId = "m-$text", senderId = "peer",
                encryptedBody = b64(byteArrayOf(1, 2, 3)), nonce = b64("""{"dh":"x"}""".toByteArray()),
                signature = b64(ByteArray(64)), pqcSignature = b64(ByteArray(8)), timestamp = 1_000L,
            ),
        )
        repo.fetchPendingAndWait()
    }

    /**
     * What the chat screen does as it comes on screen (ChatViewModel.onScreenResumed, through
     * ConversationRepositoryImpl.clearUnread): the chat is marked open, and its clear asks for its
     * turn before this returns. Its own coroutine: the clear may have to wait.
     */
    private fun TestScope.open(): Job {
        repo.setActiveConversation("conv")
        return launch(start = CoroutineStart.UNDISPATCHED) { repo.clearOpenedChatUnread("conv") }
    }

    private fun notified() = coVerify { notifications.showMessageNotification("peer", any(), "Hej", "conv", any(), any()) }

    @Test
    fun `opening a chat clears what it counted, and a message that comes while it is open isn't counted`() = runTest {
        unread = 2

        open().join()
        assertEquals(0, unread)

        receive("Hej")
        assertEquals(0, unread)
        coVerify(exactly = 0) { notifications.showMessageNotification(any(), any(), any(), any(), any(), any()) }

        // Closed: the next one counts, with a notification.
        repo.clearActiveConversation("conv")
        receive("Hej")
        assertEquals(1, unread)
        notified()
    }

    /** The next message's count waits at the database until [release] completes. */
    private fun countWaits(counting: CompletableDeferred<Unit>, release: CompletableDeferred<Unit>) {
        coEvery { conversationDao.updatePreview("conv", any(), any(), any()) } coAnswers {
            counting.complete(Unit)
            release.await()
            unread += arg<Int>(3)
        }
    }

    @Test
    fun `a message taken for one of a closed chat and counted as the chat opens goes with the open's clear`() = runTest {
        // It was asked "is its chat open?" just before the chat was opened, and is being counted.
        val counting = CompletableDeferred<Unit>()
        val mayCount = CompletableDeferred<Unit>()
        countWaits(counting, mayCount)
        val receiving = launch { receive("Hej") }
        counting.await()

        // The chat comes on screen: its clear waits for the count.
        val opening = open()
        mayCount.complete(Unit)
        receiving.join()
        opening.join()

        // Before, the clear went first and the count after it: the chat counted one message, on screen.
        assertEquals(0, unread)
    }

    @Test
    fun `a message that comes after a chat was opened and closed quickly counts, however late the open's clear is`() = runTest {
        unread = 1
        val clearing = CompletableDeferred<Unit>()
        val mayClear = CompletableDeferred<Unit>()
        coEvery { conversationDao.clearUnread("conv") } coAnswers {
            clearing.complete(Unit)
            mayClear.await()
            unread = 0
        }
        val opening = open()
        clearing.await()

        // Closed again while its count is being cleared; then a message comes.
        repo.clearActiveConversation("conv")
        val receiving = launch { receive("Hej") }
        runCurrent()
        mayClear.complete(Unit)
        opening.join()
        receiving.join()

        // Before, the message was counted first and the clear came after it: nothing counted.
        assertEquals(1, unread)
        notified()
    }

    @Test
    fun `a chat closed again while its clear waits is cleared all the same, and what comes after it counts`() = runTest {
        unread = 1
        // A message is being counted for the chat, which isn't open yet.
        val counting = CompletableDeferred<Unit>()
        val mayCount = CompletableDeferred<Unit>()
        countWaits(counting, mayCount)
        val first = launch { receive("Först") }
        counting.await()

        // Opened and closed before that count is done; then the next message comes. The clear
        // asked for its turn first, so it goes before the next message's count.
        val opening = open()
        repo.clearActiveConversation("conv")
        coEvery { conversationDao.updatePreview("conv", any(), any(), any()) } answers { unread += arg<Int>(3) }
        val next = launch { receive("Hej") }
        runCurrent()
        mayCount.complete(Unit)
        first.join()
        opening.join()
        next.join()

        // What came before the chat was opened was on screen; what came after it was closed counts.
        assertEquals(1, unread)
        notified()
    }

    @Test
    fun `a chat left with Back while its clear waits is cleared all the same`() = runTest {
        unread = 1
        val counting = CompletableDeferred<Unit>()
        val mayCount = CompletableDeferred<Unit>()
        countWaits(counting, mayCount)
        val first = launch { receive("Först") }
        counting.await()

        // The chat screen's own scope, gone with the screen.
        val screen = Job()
        repo.setActiveConversation("conv")
        launch(screen, start = CoroutineStart.UNDISPATCHED) { repo.clearOpenedChatUnread("conv") }
        repo.clearActiveConversation("conv")
        screen.cancel()
        coEvery { conversationDao.updatePreview("conv", any(), any(), any()) } answers { unread += arg<Int>(3) }
        val next = launch { receive("Hej") }
        mayCount.complete(Unit)
        first.join()
        next.join()

        // Stopped with the screen, the clear never came: the chat kept counting what was on screen.
        assertEquals(1, unread)
    }

    @Test
    fun `a message that comes while a request is accepted is stored, counted and notified after Accept`() = runTest {
        // Accept is settling the chat's notification (#112).
        val accepting = CompletableDeferred<Unit>()
        val accept = launch { arrivals.take { accepting.await() } }
        runCurrent()

        val receiving = launch { receive("Hej") }
        runCurrent()
        coVerify(exactly = 0) { messageDao.insert(any()) }
        assertEquals(0, unread)
        coVerify(exactly = 0) { notifications.showMessageNotification(any(), any(), any(), any(), any(), any()) }

        accepting.complete(Unit)
        accept.join()
        receiving.join()
        coVerify { messageDao.insert(any()) }
        assertEquals(1, unread)
        notified()
    }
}
