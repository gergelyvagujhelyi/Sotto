package com.sotto.app.ui.chat

import androidx.lifecycle.SavedStateHandle
import com.sotto.app.R
import com.sotto.app.data.repository.ReceiptManager
import com.sotto.app.domain.model.Conversation
import com.sotto.app.domain.model.Message
import com.sotto.app.domain.repository.ConversationRepository
import com.sotto.app.domain.repository.IdentityRepository
import com.sotto.app.ui.text.UiText
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/** A send or a reaction in a chat whose person deleted their account or changed their keys names them. */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatNamedErrorTest {
    private val conversations = mockk<ConversationRepository>(relaxed = true)
    private val identity = mockk<IdentityRepository>(relaxed = true)
    private val receipts = mockk<ReceiptManager>(relaxed = true)

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        every { identity.isPqcSession(any()) } returns false
        every { identity.observePqcSession(any()) } returns flowOf(false)
        every { receipts.observeUnseen(any()) } returns flowOf(0)
        every { conversations.observeBlocked(any()) } returns flowOf(false)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun chat(peerDeleted: Boolean = false, needsSessionReset: Boolean = false): ChatViewModel {
        every { conversations.getConversation("conv-1") } returns flowOf(
            Conversation(
                id = "conv-1",
                contactId = "peer-1",
                contactDisplayName = "Maja Sjöberg",
                lastMessagePreview = "Hej!",
                lastMessageTimestamp = null,
                unreadCount = 0,
                isEncrypted = true,
                isApproved = true,
                peerDeleted = peerDeleted,
                needsSessionReset = needsSessionReset,
            ),
        )
        return ChatViewModel(
            savedStateHandle = SavedStateHandle(mapOf("conversationId" to "conv-1", "contactId" to "peer-1")),
            messageRepository = mockk(relaxed = true),
            conversationRepository = conversations,
            identityRepository = identity,
            sendMessage = mockk(relaxed = true),
            receiptManager = receipts,
            sendMyName = mockk(relaxed = true),
            appContext = mockk(relaxed = true),
            webSocketClient = mockk(relaxed = true),
        )
    }

    private fun ChatViewModel.trySend(): UiText? {
        composer.replaceText("Hej")
        send()
        return sendError.value
    }

    @Test
    fun `sending to someone who deleted their account names them`() {
        assertEquals(
            UiText.res(R.string.chat_error_peer_deleted_named, "Maja Sjöberg"),
            chat(peerDeleted = true).trySend(),
        )
    }

    @Test
    fun `sending to someone whose keys changed names them`() {
        assertEquals(
            UiText.res(R.string.chat_error_keys_rotated_named, "Maja Sjöberg"),
            chat(needsSessionReset = true).trySend(),
        )
    }

    private fun ChatViewModel.tryReact(): UiText? {
        val message = mockk<Message> {
            every { canReact } returns true
            every { myReaction } returns null
        }
        react(message, "👍")
        return sendError.value
    }

    @Test
    fun `reacting where someone deleted their account names them`() {
        assertEquals(
            UiText.res(R.string.chat_error_peer_deleted_named, "Maja Sjöberg"),
            chat(peerDeleted = true).tryReact(),
        )
    }

    @Test
    fun `reacting where someone's keys changed names them`() {
        assertEquals(
            UiText.res(R.string.chat_error_keys_rotated_named, "Maja Sjöberg"),
            chat(needsSessionReset = true).tryReact(),
        )
    }
}
