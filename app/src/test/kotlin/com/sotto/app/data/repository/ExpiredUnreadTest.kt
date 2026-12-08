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

    @Before
    fun setUp() {
        mockkStatic(android.util.Log::class)
        every { android.util.Log.w(any(), any<String>()) } returns 0

        every { settings.getPrivacySettings() } returns flowOf(PrivacySettings())
        coEvery { conversationDao.getByIdOnce("conv") } returns ConversationEntity(
            id = "conv", contactId = "peer", contactDisplayName = "Astrid", lastMessagePreview = "Hemligt",
            lastMessageTimestamp = 1_000L, unreadCount = 1, isEncrypted = true,
        )
        // A group's id is no chat's.
        coEvery { conversationDao.getByIdOnce("group") } returns null
        coEvery { contactDao.getByUserId("peer") } returns ContactEntity(
            userId = "peer", displayName = "Astrid", publicIdentityKey = ByteArray(32), publicSigningKey = ByteArray(32),
        )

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
        )
    }

    @After
    fun tearDown() = unmockkAll()

    /** The sweep finds these chats with unread messages whose time has run out. */
    private fun expiredUnreadIn(vararg chats: String) {
        coEvery { messageDao.chatsWithUnseenExpired(any()) } returns chats.toList()
        coEvery { messageDao.deleteExpired(any()) } returns chats.size
    }

    @Test
    fun `an unread message that disappears takes its unread count and its place in the notification with it`() = runTest {
        expiredUnreadIn("conv")

        repo.deleteExpiredMessages()

        coVerify { conversationDao.capUnreadToUnseen("conv") }
        // Brought up to date: it lists what is still unread, and goes when nothing is.
        coVerify { notifications.refreshAfterUnsend("conv", "peer", "Astrid") }
    }

    @Test
    fun `a group's is the group's to put right`() = runTest {
        expiredUnreadIn("group")

        repo.deleteExpiredMessages()

        coVerify { groupRepo.unreadMessagesGone("group") }
        coVerify(exactly = 0) { conversationDao.capUnreadToUnseen(any()) }
    }

    @Test
    fun `the history limit taking an unread message does the same`() = runTest {
        every { settings.getPrivacySettings() } returns flowOf(PrivacySettings(localDataRetentionDays = 30))
        coEvery { messageDao.chatsWithUnseenOlderThan(any()) } returns listOf("conv")
        coEvery { messageDao.deleteAllOlderThan(any()) } returns 1

        repo.deleteExpiredMessages()

        coVerify { conversationDao.capUnreadToUnseen("conv") }
        coVerify { notifications.refreshAfterUnsend("conv", "peer", "Astrid") }
    }

    @Test
    fun `the open chat's count is put right too, and no notification is touched for it`() = runTest {
        expiredUnreadIn("conv")
        repo.setActiveConversation("conv")

        repo.deleteExpiredMessages()

        coVerify { conversationDao.capUnreadToUnseen("conv") }
        coVerify(exactly = 0) { notifications.refreshAfterUnsend(any(), any(), any()) }
    }

    @Test
    fun `messages that were read, or sent, change no count and no notification when they go`() = runTest {
        coEvery { messageDao.chatsWithUnseenExpired(any()) } returns emptyList()
        coEvery { messageDao.deleteExpired(any()) } returns 3

        repo.deleteExpiredMessages()

        coVerify(exactly = 0) { conversationDao.capUnreadToUnseen(any()) }
        coVerify(exactly = 0) { notifications.refreshAfterUnsend(any(), any(), any()) }
        coVerify(exactly = 0) { groupRepo.unreadMessagesGone(any()) }
    }

    @Test
    fun `a sweep that fails after the messages are gone still puts their chats right`() = runTest {
        expiredUnreadIn("conv")
        // The chat list's lines can't be cleared just now: the messages are deleted all the same.
        coEvery { conversationDao.clearPreviewsWithoutMessage() } throws IllegalStateException("database is busy")

        runCatching { repo.deleteExpiredMessages() }

        coVerify { conversationDao.capUnreadToUnseen("conv") }
        coVerify { notifications.refreshAfterUnsend("conv", "peer", "Astrid") }
    }

    @Test
    fun `a sweep that is stopped once the messages are gone still puts their chats right`() = runTest {
        expiredUnreadIn("conv")
        // What stops a background job (no connection any more) lands in the middle of the sweep.
        val sweep = launch(start = CoroutineStart.UNDISPATCHED) {
            coEvery { messageDao.deleteExpired(any()) } coAnswers { this@launch.cancel(); 1 }
            // The database's next call is where a stopped job would notice and leave.
            coEvery { conversationDao.clearPreviewsWithoutMessage() } coAnswers { yield() }
            repo.deleteExpiredMessages()
        }
        sweep.join()

        coVerify { conversationDao.capUnreadToUnseen("conv") }
        coVerify { notifications.refreshAfterUnsend("conv", "peer", "Astrid") }
    }

    @Test
    fun `one chat that can't be put right doesn't stop the next`() = runTest {
        expiredUnreadIn("conv", "group")
        coEvery { conversationDao.capUnreadToUnseen("conv") } throws IllegalStateException("database is busy")

        repo.deleteExpiredMessages()

        coVerify { groupRepo.unreadMessagesGone("group") }
    }
}
