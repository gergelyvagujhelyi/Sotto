package com.sotto.app.domain.usecase

import com.sotto.app.domain.repository.ConversationRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.Test

/** Calling someone accepts them (#255). */
@OptIn(ExperimentalCoroutinesApi::class)
class AcceptByCallingTest {

    private val conversations = mockk<ConversationRepository>(relaxed = true)
    private val sendMyName = mockk<SendMyNameUseCase>(relaxed = true)

    private fun called(accepted: Boolean) {
        coEvery { conversations.hasChat("peer") } returns true
        coEvery { conversations.acceptByCalling("peer", any()) } returns accepted
        val out = AcceptByCallingUseCase(conversations, sendMyName, UnconfinedTestDispatcher())("peer")
        coVerify(exactly = 0) { conversations.acceptByCalling(any(), any()) }
        // The chat goes before the call is out: what counts is that it was there.
        coEvery { conversations.hasChat("peer") } returns false
        out()
        coVerify(exactly = 1) { conversations.acceptByCalling("peer", hadChat = true) }
    }

    @Test
    fun `someone accepted once the call is out gets the user's name`() {
        called(accepted = true)
        verify(exactly = 1) { sendMyName("peer") }
    }

    @Test
    fun `someone not accepted gets no name`() {
        called(accepted = false)
        verify(exactly = 0) { sendMyName(any()) }
    }
}
