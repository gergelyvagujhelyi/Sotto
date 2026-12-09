package com.sotto.app.data.repository

import com.sotto.app.data.local.dao.BlockedUserDao
import com.sotto.app.data.local.dao.ContactDao
import com.sotto.app.data.local.dao.ConversationDao
import com.sotto.app.data.local.dao.MessageDao
import com.sotto.app.data.local.entity.ConversationEntity
import com.sotto.app.domain.repository.MessageRepository
import com.sotto.app.notification.ChatNotificationManager
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ClearUnreadTest {
    private val conversationDao = mockk<ConversationDao>(relaxed = true)
    private val messageDao = mockk<MessageDao>(relaxed = true)
    private val notifications = mockk<ChatNotificationManager>(relaxed = true)
    private val messages = mockk<MessageRepository>(relaxed = true)
    private val repository = ConversationRepositoryImpl(
        conversationDao = conversationDao,
        messageDao = messageDao,
        contactDao = mockk<ContactDao>(relaxed = true),
        notificationManager = dagger.Lazy { notifications },
        blockedUserDao = mockk<BlockedUserDao>(relaxed = true),
        messages = dagger.Lazy { messages },
    )

    @Test
    fun `opening a chat clears its message and missed-call notifications`() = runTest {
        // The missed-call one stayed before 0.6.7, so its count would have gone on from calls
        // the user had already seen in the chat.
        val chat = mockk<ConversationEntity> {
            every { id } returns "conv-1"
            every { contactId } returns "peer-1"
        }
        coEvery { conversationDao.getByIdOnce("conv-1") } returns chat

        repository.clearUnread("conv-1")

        // The count, in one step with messages being counted (OpenChatUnreadTest).
        coVerify { messages.clearOpenedChatUnread("conv-1") }
        verify { notifications.cancelNotification("conv-1", "peer-1") }
    }

    @Test
    fun `a chat left with Back while its count waits for its turn has its notifications cleared all the same`() = runTest {
        val chat = mockk<ConversationEntity> {
            every { id } returns "conv-1"
            every { contactId } returns "peer-1"
        }
        coEvery { conversationDao.getByIdOnce("conv-1") } returns chat
        // A message is being counted: the clear waits for it.
        val mayClear = kotlinx.coroutines.CompletableDeferred<Unit>()
        coEvery { messages.clearOpenedChatUnread("conv-1") } coAnswers { mayClear.await() }

        // The chat screen's own scope, gone with the screen.
        val screen = kotlinx.coroutines.Job()
        launch(screen) { repository.clearUnread("conv-1") }
        runCurrent()
        screen.cancel()
        mayClear.complete(Unit)
        advanceUntilIdle()

        verify { notifications.cancelNotification("conv-1", "peer-1") }
    }

    /** A message request as the chat list holds it: not accepted yet. */
    private fun request() = ConversationEntity(
        id = "conv-1", contactId = "peer-1", contactDisplayName = "Cecilia", lastMessagePreview = "Wants to connect",
        lastMessageTimestamp = 1_000L, unreadCount = 1, isEncrypted = true, isApproved = false,
    )

    /** A request with its notification in the shade, and [unread] messages of theirs. */
    private fun requestWaits(unread: Int = 0) {
        coEvery { conversationDao.getByIdOnce("conv-1") } returns request()
        coEvery { messageDao.unreadToNotify("conv-1") } returns unread
        every { notifications.showsOrJustPosted("conv-1") } returns true
    }

    private fun nothingPosted() =
        coVerify(exactly = 0) { notifications.showMessageNotification(any(), any(), any(), any(), any(), any()) }

    @Test
    fun `accepting a request with nothing to read clears its Wants to connect notification`() = runTest {
        requestWaits()

        repository.approveConversation("conv-1")

        coVerify { conversationDao.approve("conv-1") }
        // Only the message notification: a missed call is still to be seen in the chat.
        verify { notifications.cancelNotification("conv-1", null) }
        nothingPosted()
    }

    @Test
    fun `accepting a request with unread messages keeps the notification that lists them`() = runTest {
        requestWaits(unread = 2)

        repository.approveConversation("conv-1")

        coVerify { conversationDao.approve("conv-1") }
        verify(exactly = 0) { notifications.cancelNotification(any(), any()) }
        nothingPosted()
    }

    @Test
    fun `accepting a request leaves only their messages counted as unread`() = runTest {
        // A request from before "Wants to connect" stopped being counted has one too many.
        requestWaits()

        repository.approveConversation("conv-1")

        coVerify { conversationDao.capUnreadToUnseen("conv-1") }
    }

    @Test
    fun `a message that comes while the request is accepted keeps its notification`() = runTest {
        requestWaits()
        // Nothing to read when Accept looks; the message is there once its notification was taken away.
        coEvery { messageDao.unreadToNotify("conv-1") } returnsMany listOf(0, 1)

        repository.approveConversation("conv-1")

        verify { notifications.cancelNotification("conv-1", null) }
        // With its sound: the message's own notification may have been cut off mid-alert.
        coVerify { notifications.showMessageNotification("peer-1", "Cecilia", "", "conv-1", isReaction = false, silent = false) }
    }

    @Test
    fun `a message that is stored but not counted yet when the request is accepted gets no empty notification`() = runTest {
        requestWaits()
        // Their first message is being taken in: its row is there at the second look, but the chat
        // doesn't count it yet, and a notification lists what the chat counts. Asked for now, it
        // would have nothing to list and would sound; the message posts its own in a moment.
        coEvery { messageDao.unreadToNotify("conv-1") } returns 0

        repository.approveConversation("conv-1")

        verify { notifications.cancelNotification("conv-1", null) }
        nothingPosted()
    }

    @Test
    fun `accepting a request in its open chat posts no notification for it`() = runTest {
        requestWaits()
        // The open chat shows no notification, and a message that comes now posts none.
        every { notifications.showsOrJustPosted("conv-1") } returns false
        coEvery { messageDao.unreadToNotify("conv-1") } returnsMany listOf(0, 1)

        repository.approveConversation("conv-1")

        coVerify { conversationDao.approve("conv-1") }
        verify(exactly = 0) { notifications.cancelNotification(any(), any()) }
        nothingPosted()
    }

    @Test
    fun `a notification that can't be handled doesn't stop the request being accepted`() = runTest {
        requestWaits()
        every { notifications.cancelNotification(any(), any()) } throws IllegalStateException("no notification service")

        repository.approveConversation("conv-1")

        coVerify { conversationDao.approve("conv-1") }
        coVerify { conversationDao.capUnreadToUnseen("conv-1") }
    }

    @Test
    fun `an Accept that is stopped while its notification is settled stops there`() = runTest {
        requestWaits()
        every { notifications.showsOrJustPosted("conv-1") } throws kotlinx.coroutines.CancellationException("the screen went")

        val result = runCatching { repository.approveConversation("conv-1") }

        // Accepted all the same, but the stopped caller isn't carried on as if nothing happened.
        coVerify { conversationDao.approve("conv-1") }
        assertTrue(result.exceptionOrNull() is kotlinx.coroutines.CancellationException)
    }

    @Test
    fun `adding someone whose request waits accepts it the same way`() = runTest {
        requestWaits()
        coEvery { conversationDao.getByContactId("peer-1") } returns request()

        assertEquals("conv-1", repository.getOrCreateConversation("peer-1"))

        coVerify { conversationDao.approve("conv-1") }
        coVerify { conversationDao.capUnreadToUnseen("conv-1") }
        verify { notifications.cancelNotification("conv-1", null) }
    }

    @Test
    fun `adding someone whose chat was just made as accepted settles nothing of a request`() = runTest {
        // A verified contact's name made the chat between this phone's look and its insert:
        // it is no request, and its notification is theirs to keep.
        coEvery { conversationDao.getByContactId("peer-1") } returns null
        coEvery { conversationDao.getOrInsert(any()) } returns "conv-1"
        coEvery { conversationDao.getByIdOnce("conv-1") } returns request().copy(isApproved = true)
        coEvery { messageDao.unreadToNotify("conv-1") } returns 0
        every { notifications.showsOrJustPosted("conv-1") } returns true

        assertEquals("conv-1", repository.getOrCreateConversation("peer-1"))

        coVerify(exactly = 0) { conversationDao.capUnreadToUnseen(any()) }
        verify(exactly = 0) { notifications.cancelNotification(any(), any()) }
    }
}
