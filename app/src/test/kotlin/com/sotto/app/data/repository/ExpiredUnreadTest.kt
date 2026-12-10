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
import com.sotto.app.data.local.dao.Swept
import com.sotto.app.data.local.entity.ContactEntity
import com.sotto.app.data.local.entity.ConversationEntity
import com.sotto.app.data.remote.ApiService
import com.sotto.app.domain.model.PrivacySettings
import com.sotto.app.domain.repository.CryptoEngine
import com.sotto.app.domain.repository.SettingsRepository
import com.sotto.app.notification.ChatNotificationManager
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Unread messages that are deleted without being read: a disappearing message whose time ran
 * out, or one the history limit took. Seen on the test phone: five minutes after a "5 minutes"
 * message should have gone, its text was still in the notification shade, and the chat list
 * counted it as unread for a chat with nothing in it.
 */
class ExpiredUnreadTest {
    private val messageDao = mockk<MessageDao>(relaxed = true)
    private val conversationDao = mockk<ConversationDao>(relaxed = true)
    private val contactDao = mockk<ContactDao>(relaxed = true)
    private val notifications = mockk<ChatNotificationManager>(relaxed = true)
    private val groupRepo = mockk<GroupRepositoryImpl>(relaxed = true)
    private val settings = mockk<SettingsRepository>(relaxed = true)
    private lateinit var repo: MessageRepositoryImpl

    private val conv = ConversationEntity(
        id = "conv", contactId = "peer", contactDisplayName = "Astrid", lastMessagePreview = "Hemligt",
        lastMessageTimestamp = 1_000L, unreadCount = 1, isEncrypted = true,
    )
    private val astrid = ContactEntity(
        userId = "peer", displayName = "Astrid", publicIdentityKey = ByteArray(32), publicSigningKey = ByteArray(32),
    )

    @Before
    fun setUp() {
        mockkStatic(android.util.Log::class)
        every { android.util.Log.w(any(), any<String>()) } returns 0

        every { settings.getPrivacySettings() } returns flowOf(PrivacySettings())
        coEvery { conversationDao.getByIdOnce("conv") } returns conv
        // A group's id is no chat's.
        coEvery { conversationDao.getByIdOnce("group") } returns null
        coEvery { contactDao.getByUserId("peer") } returns astrid
        // No count left too high, and nothing due, unless a test says so.
        coEvery { conversationDao.lowerCountsLeftTooHigh() } returns emptyList()
        coEvery { messageDao.sweepExpired(any()) } returns Swept(deleted = 0, lostUnread = emptyList())
        coEvery { messageDao.sweepOlderThan(any()) } returns Swept(deleted = 0, lostUnread = emptyList())
        // No chat notification in the shade, unless a test says so.
        every { notifications.shownUnreadCounts() } returns emptyMap()

        repo = MessageRepositoryImpl(
            messageDao = messageDao,
            conversationDao = conversationDao,
            contactDao = contactDao,
            apiService = mockk<ApiService>(relaxed = true),
            cryptoEngine = mockk<CryptoEngine>(relaxed = true),
            keyManager = mockk<KeyManager>(relaxed = true),
            pqcProvider = mockk<PqcProvider>(relaxed = true),
            sessionResetSender = mockk<SessionResetSender>(relaxed = true),
            notificationManager = notifications,
            keyVerifier = mockk<ContactKeyVerifier>(relaxed = true),
            settingsRepository = javax.inject.Provider { settings },
            blockedUserDao = mockk<BlockedUserDao>(relaxed = true),
            contactNames = mockk<ContactNameStore>(relaxed = true),
            mediaStore = mockk<com.sotto.app.data.media.MediaStore>(relaxed = true),
            fileDrop = mockk<com.sotto.app.data.media.FileDrop>(relaxed = true),
            transfers = mockk<com.sotto.app.worker.FileTransfers>(relaxed = true),
            context = mockk<Context>(relaxed = true),
            groups = javax.inject.Provider { groupRepo },
            resend = mockk<com.sotto.app.worker.ResendScheduler>(relaxed = true),
            backgroundOffers = mockk<com.sotto.app.connection.BackgroundOfferStore>(relaxed = true),
            receiveRetries = ReceiveRetries.inMemory(),
            deliveryLog = mockk<com.sotto.app.connection.DeliveryLog>(relaxed = true),
            calls = javax.inject.Provider { mockk(relaxed = true) },
            arrivals = ArrivalTurn(),
        )
    }

    @After
    fun tearDown() = unmockkAll()

    /**
     * The sweep deletes unread messages whose time has run out in these chats. Their unread counts
     * go down in the same step, inside the database (SweepSqlTest): what is left to do here is
     * their notifications.
     */
    private fun expiredUnreadIn(vararg chats: String) {
        coEvery { messageDao.sweepExpired(any()) } returns Swept(deleted = chats.size, lostUnread = chats.toList())
    }

    @Test
    fun `an unread message that disappears takes its place in the notification with it`() = runTest {
        expiredUnreadIn("conv")

        repo.deleteExpiredMessages()

        // Brought up to date: it lists what is still unread, and goes when nothing is.
        coVerify { notifications.refreshAfterUnsend("conv", "peer", "Astrid", any()) }
        // No history limit is set: nothing is deleted by age.
        coVerify(exactly = 0) { messageDao.sweepOlderThan(any()) }
    }

    @Test
    fun `a request's notification is brought up to date as a request's`() = runTest {
        // Rebuilt from what is stored alone, a request whose only message disappeared lost its
        // notification, while the chat list still showed the request.
        coEvery { conversationDao.getByIdOnce("req") } returns conv.copy(id = "req", isApproved = false)
        expiredUnreadIn("req")

        repo.deleteExpiredMessages()

        val isRequest = io.mockk.slot<suspend () -> Boolean>()
        coVerify { notifications.refreshAfterUnsend("req", "peer", "Astrid", capture(isRequest)) }
        assertTrue(isRequest.captured())
        // Asked as it is when the notification's turn comes: accepted by then, it is no request.
        coEvery { conversationDao.getByIdOnce("req") } returns conv.copy(id = "req", isApproved = true)
        assertFalse(isRequest.captured())
    }

    @Test
    fun `a group's notification is the group's to bring up to date`() = runTest {
        expiredUnreadIn("group")

        repo.deleteExpiredMessages()

        coVerify { groupRepo.unreadMessagesGone("group") }
        coVerify(exactly = 0) { notifications.refreshAfterUnsend(any(), any(), any(), any()) }
    }

    @Test
    fun `the history limit taking an unread message does the same`() = runTest {
        every { settings.getPrivacySettings() } returns flowOf(PrivacySettings(localDataRetentionDays = 30))
        coEvery { messageDao.sweepOlderThan(any()) } returns Swept(deleted = 1, lostUnread = listOf("conv"))

        repo.deleteExpiredMessages()

        coVerify { notifications.refreshAfterUnsend("conv", "peer", "Astrid", any()) }
    }

    @Test
    fun `no notification is touched for the open chat`() = runTest {
        expiredUnreadIn("conv")
        repo.setActiveConversation("conv")

        repo.deleteExpiredMessages()

        coVerify(exactly = 0) { notifications.refreshAfterUnsend(any(), any(), any(), any()) }
    }

    @Test
    fun `messages that were read, or sent, touch no notification when they go`() = runTest {
        coEvery { messageDao.sweepExpired(any()) } returns Swept(deleted = 3, lostUnread = emptyList())

        repo.deleteExpiredMessages()

        coVerify(exactly = 0) { notifications.refreshAfterUnsend(any(), any(), any(), any()) }
        coVerify(exactly = 0) { groupRepo.unreadMessagesGone(any()) }
        // Their words leave the group list all the same (a chat's line goes in the delete: SweepSqlTest).
        coVerify { groupRepo.dropLinesOfGoneMessages() }
    }

    @Test
    fun `a sweep that fails after the messages are gone still brings their notifications up to date`() = runTest {
        expiredUnreadIn("conv")
        // The group list's lines can't be cleared just now: the messages are deleted all the same.
        coEvery { groupRepo.dropLinesOfGoneMessages() } throws IllegalStateException("database is busy")

        runCatching { repo.deleteExpiredMessages() }

        coVerify { notifications.refreshAfterUnsend("conv", "peer", "Astrid", any()) }
    }

    @Test
    fun `a delete that fails touches no notification`() = runTest {
        // Nothing was deleted: the message is still there, unread, and its notification is right as it is.
        coEvery { messageDao.sweepExpired(any()) } throws IllegalStateException("database is busy")

        runCatching { repo.deleteExpiredMessages() }

        coVerify(exactly = 0) { notifications.refreshAfterUnsend(any(), any(), any(), any()) }
        coVerify(exactly = 0) { groupRepo.unreadMessagesGone(any()) }
    }

    @Test
    fun `the history limit's delete failing doesn't keep back what the first delete took`() = runTest {
        every { settings.getPrivacySettings() } returns flowOf(PrivacySettings(localDataRetentionDays = 30))
        expiredUnreadIn("conv")
        coEvery { messageDao.sweepOlderThan(any()) } throws IllegalStateException("database is busy")

        runCatching { repo.deleteExpiredMessages() }

        coVerify { notifications.refreshAfterUnsend("conv", "peer", "Astrid", any()) }
    }

    @Test
    fun `a sweep that is stopped once the messages are gone still brings their notifications up to date`() = runTest {
        // Where a stopped job would notice and leave: each call to the database after it was stopped.
        coEvery { groupRepo.dropLinesOfGoneMessages() } coAnswers { yield() }
        coEvery { conversationDao.getByIdOnce("conv") } coAnswers { yield(); conv }
        coEvery { contactDao.getByUserId("peer") } coAnswers { yield(); astrid }
        val sweep = launch(start = CoroutineStart.UNDISPATCHED) {
            // What stops a background job (no connection any more) lands in the middle of the sweep.
            coEvery { messageDao.sweepExpired(any()) } coAnswers {
                this@launch.cancel()
                Swept(deleted = 1, lostUnread = listOf("conv"))
            }
            repo.deleteExpiredMessages()
        }
        sweep.join()

        coVerify { notifications.refreshAfterUnsend("conv", "peer", "Astrid", any()) }
    }

    @Test
    fun `a sweep that is stopped during its first delete finishes that one, and leaves the rest`() = runTest {
        // A background job that is told to stop isn't kept going through the whole sweep.
        every { settings.getPrivacySettings() } returns flowOf(PrivacySettings(localDataRetentionDays = 30))
        val sweep = launch(start = CoroutineStart.UNDISPATCHED) {
            coEvery { messageDao.sweepExpired(any()) } coAnswers {
                this@launch.cancel()
                Swept(deleted = 1, lostUnread = listOf("conv"))
            }
            repo.deleteExpiredMessages()
        }
        sweep.join()

        coVerify { notifications.refreshAfterUnsend("conv", "peer", "Astrid", any()) }
        coVerify(exactly = 0) { messageDao.sweepOlderThan(any()) }
    }

    @Test
    fun `a delete that fails doesn't keep the rest of the sweep from being done, and is still passed on`() = runTest {
        every { settings.getPrivacySettings() } returns flowOf(PrivacySettings(localDataRetentionDays = 30))
        coEvery { messageDao.sweepExpired(any()) } throws IllegalStateException("database is busy")

        val result = runCatching { repo.deleteExpiredMessages() }

        coVerify { messageDao.sweepOlderThan(any()) }
        coVerify { groupRepo.prune() }
        // The background job that asked tries again.
        assertTrue(result.isFailure)
    }

    @Test
    fun `a sweep that is stopped during its delete still takes the messages' words off a group's line`() = runTest {
        var cleared = false
        coEvery { groupRepo.dropLinesOfGoneMessages() } coAnswers { yield(); cleared = true }
        val sweep = launch(start = CoroutineStart.UNDISPATCHED) {
            coEvery { messageDao.sweepExpired(any()) } coAnswers {
                this@launch.cancel()
                Swept(deleted = 1, lostUnread = emptyList())
            }
            repo.deleteExpiredMessages()
        }
        sweep.join()

        assertTrue(cleared)
    }

    @Test
    fun `every sweep puts right a chat's count that is higher than the messages there are for it, and its notification`() = runTest {
        coEvery { conversationDao.lowerCountsLeftTooHigh() } returns listOf("conv")
        coEvery { messageDao.getUnseenIncomingTexts("conv", any()) } returns listOf(com.sotto.app.data.local.dao.UnseenText("Ny", 2_000L))

        repo.deleteExpiredMessages()

        coVerify { conversationDao.lowerCountsLeftTooHigh() }
        // It gave the old number: it lists what is unread now, and goes when nothing is.
        coVerify { notifications.refreshAfterUnsend("conv", "peer", "Astrid", any()) }
    }

    @Test
    fun `a corrected count with nothing unread left takes no notification down`() = runTest {
        // What shows then is no counted message: a reaction, which isn't stored, and stays.
        coEvery { conversationDao.lowerCountsLeftTooHigh() } returns listOf("conv")
        coEvery { messageDao.getUnseenIncomingTexts("conv", any()) } returns emptyList()

        repo.deleteExpiredMessages()

        coVerify(exactly = 0) { notifications.refreshAfterUnsend(any(), any(), any(), any()) }
        coVerify(exactly = 0) { notifications.cancelNotification(any(), any()) }
    }

    @Test
    fun `one chat that fails while its notification is brought up to date doesn't stop the next`() = runTest {
        coEvery { conversationDao.lowerCountsLeftTooHigh() } returns listOf("broken", "conv")
        coEvery { conversationDao.getByIdOnce("broken") } throws kotlinx.coroutines.CancellationException("an inner scope")
        coEvery { messageDao.getUnseenIncomingTexts("conv", any()) } returns listOf(com.sotto.app.data.local.dao.UnseenText("Ny", 2_000L))

        repo.deleteExpiredMessages()

        coVerify { notifications.refreshAfterUnsend("conv", "peer", "Astrid", any()) }
    }

    @Test
    fun `a corrected count of the open chat touches no notification`() = runTest {
        coEvery { conversationDao.lowerCountsLeftTooHigh() } returns listOf("conv")
        repo.setActiveConversation("conv")

        repo.deleteExpiredMessages()

        coVerify(exactly = 0) { notifications.refreshAfterUnsend(any(), any(), any(), any()) }
    }

    @Test
    fun `counts that can't be put right just now don't stop the sweep`() = runTest {
        coEvery { conversationDao.lowerCountsLeftTooHigh() } throws IllegalStateException("database is busy")

        repo.deleteExpiredMessages()

        coVerify { groupRepo.prune() }
    }

    @Test
    fun `a job stopped during the sweep's delete doesn't go on to put counts right`() = runTest {
        val sweep = launch(start = CoroutineStart.UNDISPATCHED) {
            coEvery { messageDao.sweepExpired(any()) } coAnswers {
                this@launch.cancel()
                Swept(deleted = 0, lostUnread = emptyList())
            }
            repo.deleteExpiredMessages()
        }
        sweep.join()

        coVerify(exactly = 0) { conversationDao.lowerCountsLeftTooHigh() }
        coVerify(exactly = 0) { groupRepo.prune() }
    }

    @Test
    fun `a job stopped once counts are lowered still brings their notifications up to date`() = runTest {
        // The lowered counts are right now: the next sweep wouldn't name these chats again.
        coEvery { messageDao.getUnseenIncomingTexts("conv", any()) } returns listOf(com.sotto.app.data.local.dao.UnseenText("Ny", 2_000L))
        coEvery { conversationDao.getByIdOnce("conv") } coAnswers { yield(); conv }
        coEvery { contactDao.getByUserId("peer") } coAnswers { yield(); astrid }
        val sweep = launch(start = CoroutineStart.UNDISPATCHED) {
            coEvery { conversationDao.lowerCountsLeftTooHigh() } coAnswers {
                this@launch.cancel()
                listOf("conv")
            }
            repo.deleteExpiredMessages()
        }
        sweep.join()

        coVerify { notifications.refreshAfterUnsend("conv", "peer", "Astrid", any()) }
    }

    @Test
    fun `a request whose count is put right keeps its notification`() = runTest {
        // A request from before 0.7.49 counted its "Wants to connect". Its notification says that,
        // which is no stored message: rebuilt, it would go before the request is answered.
        coEvery { conversationDao.getByIdOnce("req") } returns conv.copy(id = "req", isApproved = false)
        coEvery { conversationDao.lowerCountsLeftTooHigh() } returns listOf("req")

        repo.deleteExpiredMessages()

        coVerify(exactly = 0) { notifications.refreshAfterUnsend(any(), any(), any(), any()) }
        coVerify(exactly = 0) { notifications.cancelNotification(any(), any()) }
    }

    @Test
    fun `one chat whose notification can't be brought up to date doesn't stop the next`() = runTest {
        expiredUnreadIn("conv", "group")
        coEvery { notifications.refreshAfterUnsend("conv", any(), any(), any()) } throws IllegalStateException("no such channel")

        repo.deleteExpiredMessages()

        coVerify { groupRepo.unreadMessagesGone("group") }
    }

    @Test
    fun `a notification left giving a deleted message is brought up to date at the next sweep`() = runTest {
        // Sotto stopped between the delete and the notification: this sweep deletes nothing, and
        // only the shade still lists the message (posted for 1 unread, none left).
        every { notifications.shownUnreadCounts() } returns mapOf(com.sotto.app.notification.notificationIdOf("conv") to 1)
        coEvery { messageDao.chatIds() } returns listOf("conv", "group")
        coEvery { messageDao.unreadToNotify("conv") } returns 0

        repo.deleteExpiredMessages()

        coVerify { notifications.refreshAfterUnsend("conv", "peer", "Astrid", any()) }
        coVerify(exactly = 0) { groupRepo.unreadMessagesGone(any()) }
    }

    @Test
    fun `a group's notification left giving a deleted message is the group's to bring up to date`() = runTest {
        every { notifications.shownUnreadCounts() } returns mapOf(com.sotto.app.notification.notificationIdOf("group") to 3)
        coEvery { messageDao.chatIds() } returns listOf("conv", "group")
        coEvery { messageDao.unreadToNotify("group") } returns 2

        repo.deleteExpiredMessages()

        coVerify { groupRepo.unreadMessagesGone("group") }
        coVerify(exactly = 0) { notifications.refreshAfterUnsend(any(), any(), any(), any()) }
    }

    @Test
    fun `a notification that gives what is unread is left as it is`() = runTest {
        every { notifications.shownUnreadCounts() } returns mapOf(com.sotto.app.notification.notificationIdOf("conv") to 1)
        coEvery { messageDao.chatIds() } returns listOf("conv")
        coEvery { messageDao.unreadToNotify("conv") } returns 1

        repo.deleteExpiredMessages()

        coVerify(exactly = 0) { notifications.refreshAfterUnsend(any(), any(), any(), any()) }
    }

    @Test
    fun `with no chat notification in the shade the database isn't asked`() = runTest {
        every { notifications.shownUnreadCounts() } returns emptyMap()

        repo.deleteExpiredMessages()

        coVerify(exactly = 0) { messageDao.chatIds() }
    }

    @Test
    fun `one chat whose count can't be read doesn't keep the shade check from the next`() = runTest {
        every { notifications.shownUnreadCounts() } returns mapOf(
            com.sotto.app.notification.notificationIdOf("broken") to 1,
            com.sotto.app.notification.notificationIdOf("conv") to 1,
        )
        coEvery { messageDao.chatIds() } returns listOf("broken", "conv")
        coEvery { messageDao.unreadToNotify("broken") } throws IllegalStateException("database is busy")
        coEvery { messageDao.unreadToNotify("conv") } returns 0

        repo.deleteExpiredMessages()

        coVerify { notifications.refreshAfterUnsend("conv", "peer", "Astrid", any()) }
        coVerify(exactly = 1) { notifications.refreshAfterUnsend(any(), any(), any(), any()) }
    }
}
