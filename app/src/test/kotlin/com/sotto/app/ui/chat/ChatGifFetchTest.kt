package com.sotto.app.ui.chat

import androidx.lifecycle.SavedStateHandle
import app.cash.turbine.test
import com.sotto.app.domain.model.BlockedUser
import com.sotto.app.domain.repository.ConversationRepository
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** GIFs come down by themselves only once it's known that their sender isn't blocked. */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatGifFetchTest {
    private val blocked = MutableSharedFlow<List<BlockedUser>>(replay = 1)

    @Before
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun chat() = ChatViewModel(
        savedStateHandle = SavedStateHandle(mapOf("conversationId" to "conv-1", "contactId" to "peer-1")),
        messageRepository = mockk(relaxed = true),
        conversationRepository = mockk<ConversationRepository>(relaxed = true) { every { getBlockedUsers() } returns blocked },
        identityRepository = mockk(relaxed = true),
        sendMessage = mockk(relaxed = true),
        receiptManager = mockk(relaxed = true),
        sendMyName = mockk(relaxed = true),
        appContext = mockk(relaxed = true),
        webSocketClient = mockk(relaxed = true),
    )

    @Test
    fun `not while the database hasn't said who is blocked, and not from those who are`() = runTest {
        chat().blockedIds.test {
            assertFalse(fetchesGifsOf("peer-1", awaitItem()))
            blocked.emit(listOf(BlockedUser("peer-1", "Maja"), BlockedUser("peer-2", "Nils")))
            val ids = awaitItem()
            assertFalse(fetchesGifsOf("peer-1", ids))
            assertTrue(fetchesGifsOf("peer-3", ids))
            blocked.emit(listOf(BlockedUser("peer-2", "Nils")))
            assertTrue(fetchesGifsOf("peer-1", awaitItem()))
        }
    }
}
