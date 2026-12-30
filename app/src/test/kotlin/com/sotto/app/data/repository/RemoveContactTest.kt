package com.sotto.app.data.repository

import com.sotto.app.data.local.dao.BlockedUserDao
import com.sotto.app.data.local.dao.ContactDao
import com.sotto.app.data.local.dao.ConversationDao
import com.sotto.app.data.local.dao.MessageDao
import com.sotto.app.data.local.entity.ConversationEntity
import com.sotto.app.notification.ChatNotificationManager
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.Test

class RemoveContactTest {
    private val conversationDao = mockk<ConversationDao>(relaxed = true)
    private val messageDao = mockk<MessageDao>(relaxed = true)
    private val contactDao = mockk<ContactDao>(relaxed = true)
    private val notifications = mockk<ChatNotificationManager>(relaxed = true)
    private val messages = mockk<com.sotto.app.domain.repository.MessageRepository>(relaxed = true)
    private val owedNames = mockk<OwedNames>(relaxed = true)
    private val repository = ConversationRepositoryImpl(
        conversationDao = conversationDao,
        messageDao = messageDao,
        contactDao = contactDao,
        notificationManager = dagger.Lazy { notifications },
        blockedUserDao = mockk<BlockedUserDao>(relaxed = true),
        messages = dagger.Lazy { messages },
        arrivals = ArrivalTurn(),
        owedNames = owedNames,
        groupDao = mockk(relaxed = true),
    )

    @Test
    fun `only someone the user chose gets a name that waited for them`() = runTest {
        fun contact(verified: Boolean = false, groupOnly: Boolean = false) = mockk<com.sotto.app.data.local.entity.ContactEntity> {
            every { this@mockk.verified } returns verified
            every { this@mockk.groupOnly } returns groupOnly
        }
        coEvery { conversationDao.getByContactId(any()) } returns null
        coEvery { contactDao.getByUserId(any()) } returns null
        org.junit.Assert.assertFalse("removed", repository.isChosen("peer-1"))
        coEvery { contactDao.getByUserId("peer-1") } returns contact(verified = true)
        org.junit.Assert.assertTrue("added", repository.isChosen("peer-1"))
        coEvery { contactDao.getByUserId("peer-1") } returns contact(verified = true, groupOnly = true)
        org.junit.Assert.assertFalse("only in a group", repository.isChosen("peer-1"))
        coEvery { contactDao.getByUserId("peer-1") } returns contact()
        coEvery { conversationDao.getByContactId("peer-1") } returns mockk { every { isApproved } returns false }
        org.junit.Assert.assertFalse("a request", repository.isChosen("peer-1"))
        coEvery { conversationDao.getByContactId("peer-1") } returns mockk { every { isApproved } returns true }
        org.junit.Assert.assertTrue("accepted", repository.isChosen("peer-1"))
    }

    @Test
    fun `a removed contact's waiting name is forgotten`() = runTest {
        coEvery { conversationDao.getByContactId(any()) } returns null
        repository.removeContact("peer-1")
        io.mockk.verify { owedNames.remove("peer-1") }
    }

    @Test
    fun `removing a contact deletes the chat with them, then the contact`() = runTest {
        val chat = mockk<ConversationEntity> {
            every { id } returns "conv-1"
            every { contactId } returns "peer-1"
        }
        coEvery { conversationDao.getByContactId("peer-1") } returns chat
        coEvery { conversationDao.getByIdOnce("conv-1") } returns chat

        repository.removeContact("peer-1")

        coVerifyOrder {
            messageDao.deleteAllForConversation("conv-1")
            conversationDao.delete("conv-1")
            contactDao.delete("peer-1")
        }
        // A leftover notification would reopen the chat.
        verify { notifications.cancelNotification("conv-1", "peer-1") }
    }

    @Test
    fun `a contact without a chat is just removed`() = runTest {
        coEvery { conversationDao.getByContactId("peer-2") } returns null

        repository.removeContact("peer-2")

        coVerify(exactly = 0) { conversationDao.delete(any()) }
        coVerify(exactly = 1) { contactDao.delete("peer-2") }
        // Added again, they start without a line about keys from before.
        coVerify(exactly = 1) { messages.forgetOwedKeyChange("peer-2") }
    }
}
