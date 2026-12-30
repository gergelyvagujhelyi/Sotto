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
    /** The turn a received message takes too (MessageRepositoryImpl). */
    private val arrivals = ArrivalTurn()
    private val repository = ConversationRepositoryImpl(
        conversationDao = conversationDao,
        messageDao = messageDao,
        contactDao = mockk<ContactDao>(relaxed = true),
        notificationManager = dagger.Lazy { notifications },
        blockedUserDao = mockk<BlockedUserDao>(relaxed = true),
        messages = dagger.Lazy { messages },
        arrivals = arrivals,
        owedNames = mockk(relaxed = true),
        groupDao = mockk(relaxed = true),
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
    fun `Accept waits for a message being taken in, and then keeps the notification it posted`() = runTest {
        requestWaits()
        // A message is being stored, counted and notified (MessageRepositoryImpl, in its turn).
        val stored = kotlinx.coroutines.CompletableDeferred<Unit>()
        val receiving = launch { arrivals.take { stored.await() } }
        runCurrent()

        val accepting = launch { repository.approveConversation("conv-1") }
        runCurrent()
        // Accepting waits for the message's turn: the message was decided on as a request's.
        coVerify(exactly = 0) { conversationDao.approve(any()) }
        coVerify(exactly = 0) { conversationDao.capUnreadToUnseen(any()) }

        // Done: it is counted, and its notification lists it.
        coEvery { messageDao.unreadToNotify("conv-1") } returns 1
        stored.complete(Unit)
        receiving.join()
        accepting.join()

        coVerify { conversationDao.approve("conv-1") }
        coVerify { conversationDao.capUnreadToUnseen("conv-1") }
        // Before, Accept could take that notification away and post it again: it sounded twice.
        verify(exactly = 0) { notifications.cancelNotification(any(), any()) }
        nothingPosted()
    }

    @Test
    fun `a cancellation within settling the notification doesn't stop the caller, which sends the name next`() = runTest {
        requestWaits()
        // A timeout within a step, not the caller's own cancellation.
        coEvery { messageDao.unreadToNotify("conv-1") } throws kotlinx.coroutines.CancellationException("a nested timeout")

        // Before, this threw, and Accept's caller stopped without sending the user's name.
        repository.approveConversation("conv-1")

        coVerify { conversationDao.approve("conv-1") }
        coVerify { conversationDao.capUnreadToUnseen("conv-1") }
    }

    @Test
    fun `an Accept left while it waits for a message's turn is settled all the same`() = runTest {
        requestWaits()
        val stored = kotlinx.coroutines.CompletableDeferred<Unit>()
        val receiving = launch { arrivals.take { stored.await() } }
        runCurrent()

        // The screen that tapped Accept goes while Accept waits for the message's turn.
        val screen = kotlinx.coroutines.Job()
        val accepting = launch(screen) { repository.approveConversation("conv-1") }
        runCurrent()
        screen.cancel()
        stored.complete(Unit)
        receiving.join()
        accepting.join()

        // Approved, and its count and "Wants to connect" notification settled: neither stays behind.
        coVerify { conversationDao.approve("conv-1") }
        coVerify { conversationDao.capUnreadToUnseen("conv-1") }
        verify { notifications.cancelNotification("conv-1", null) }
        assertTrue(accepting.isCancelled)
    }

    @Test
    fun `a message that comes while a request is accepted waits for Accept's turn`() = runTest {
        requestWaits()
        // Accept is asking whether there is anything to read.
        val asking = kotlinx.coroutines.CompletableDeferred<Unit>()
        val answer = kotlinx.coroutines.CompletableDeferred<Unit>()
        coEvery { messageDao.unreadToNotify("conv-1") } coAnswers {
            asking.complete(Unit)
            answer.await()
            0
        }
        val accepting = launch { repository.approveConversation("conv-1") }
        asking.await()

        // A message comes: its store, count and notification wait until Accept has settled its
        // notification, so they can't fall between Accept's look and its cancel.
        var taken = false
        val receiving = launch { arrivals.take { taken = true } }
        runCurrent()
        assertEquals(false, taken)

        answer.complete(Unit)
        accepting.join()
        receiving.join()
        verify { notifications.cancelNotification("conv-1", null) }
        assertEquals(true, taken)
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
        // Settling waits on the database while the screen that tapped Accept goes.
        val counted = kotlinx.coroutines.CompletableDeferred<Int>()
        coEvery { messageDao.unreadToNotify("conv-1") } coAnswers { counted.await() }
        val screen = kotlinx.coroutines.Job()
        val accepting = launch(screen) { repository.approveConversation("conv-1") }
        runCurrent()
        screen.cancel()
        counted.complete(0)
        accepting.join()

        // Settled all the same, but the stopped caller isn't carried on as if nothing happened.
        coVerify { conversationDao.approve("conv-1") }
        verify { notifications.cancelNotification("conv-1", null) }
        assertTrue(accepting.isCancelled)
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
