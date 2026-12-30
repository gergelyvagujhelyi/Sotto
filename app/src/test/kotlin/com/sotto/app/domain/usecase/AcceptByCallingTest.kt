package com.sotto.app.domain.usecase

import com.sotto.app.domain.model.Conversation
import com.sotto.app.domain.repository.ConversationRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.Test

/** Calling someone accepts them (#255). */
@OptIn(ExperimentalCoroutinesApi::class)
class AcceptByCallingTest {

    private val conversations = mockk<ConversationRepository>(relaxed = true)
    private val sendMyName = mockk<SendMyNameUseCase>(relaxed = true)

    private fun called(chosen: Boolean, blocked: Boolean, request: Boolean = true, meanwhile: () -> Unit = {}) {
        requests(request)
        coEvery { conversations.isChosen("peer") } returns chosen
        every { conversations.observeBlocked("peer") } returns flowOf(blocked)
        val out = AcceptByCallingUseCase(conversations, sendMyName, UnconfinedTestDispatcher())("peer")
        meanwhile()
        out()
    }

    private fun requests(there: Boolean) {
        val request = Conversation("conv", "peer", "Astrid", null, null, 0, true, isApproved = false)
        every { conversations.getMessageRequests() } returns flowOf(listOfNotNull(request.takeIf { there }))
    }

    @Test
    fun `not someone whose request the user rejected before the call was out`() {
        called(chosen = false, blocked = false) { requests(false) }
        coVerify(exactly = 0) { conversations.getOrCreateConversation(any()) }
        // Someone without a request, as from a group, is accepted.
        called(chosen = false, blocked = false, request = false)
        coVerify(exactly = 1) { conversations.getOrCreateConversation("peer") }
    }

    @Test
    fun `someone not accepted is accepted and gets the user's name`() {
        called(chosen = false, blocked = false)
        coVerify(exactly = 1) { conversations.getOrCreateConversation("peer") }
        verify(exactly = 1) { sendMyName("peer") }
    }

    @Test
    fun `a contact stays as they are, and someone blocked is not accepted`() {
        called(chosen = true, blocked = false)
        called(chosen = false, blocked = true)
        coVerify(exactly = 0) { conversations.getOrCreateConversation(any()) }
        verify(exactly = 0) { sendMyName(any()) }
    }
}
