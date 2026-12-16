package com.sotto.app.ui.chat

import androidx.lifecycle.SavedStateHandle
import app.cash.turbine.test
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
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/** GIFs come down by themselves only once it's known that the contact isn't blocked. */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatGifFetchTest {
    private val blocked = MutableSharedFlow<Boolean>(replay = 1)

    @Before
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun chat() = ChatViewModel(
        savedStateHandle = SavedStateHandle(mapOf("conversationId" to "conv-1", "contactId" to "peer-1")),
        messageRepository = mockk(relaxed = true),
        conversationRepository = mockk<ConversationRepository>(relaxed = true) { every { observeBlocked("peer-1") } returns blocked },
        identityRepository = mockk(relaxed = true),
        sendMessage = mockk(relaxed = true),
        receiptManager = mockk(relaxed = true),
        sendMyName = mockk(relaxed = true),
        appContext = mockk(relaxed = true),
        webSocketClient = mockk(relaxed = true),
    )

    @Test
    fun `not while the database hasn't said whether they are blocked, and not when they are`() = runTest {
        chat().mayFetchGifs.test {
            assertEquals(false, awaitItem())
            expectNoEvents()
            blocked.emit(true)
            expectNoEvents()
            blocked.emit(false)
            assertEquals(true, awaitItem())
            blocked.emit(true)
            assertEquals(false, awaitItem())
        }
    }
}
