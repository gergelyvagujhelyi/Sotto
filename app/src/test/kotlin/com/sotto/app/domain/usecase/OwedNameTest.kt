package com.sotto.app.domain.usecase

import android.content.SharedPreferences
import com.sotto.app.data.repository.OwedNames
import com.sotto.app.domain.repository.ConversationRepository
import com.sotto.app.domain.repository.IdentityRepository
import com.sotto.app.domain.repository.MessageRepository
import com.sotto.app.domain.repository.PrekeysMissingException
import com.sotto.app.worker.ResendScheduler
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The user's name for a contact whose Sotto was too old when they were added. */
class OwedNameTest {
    private val stored = mutableMapOf<String, Boolean>()
    private val prefs = mockk<SharedPreferences> {
        every { all } answers { stored.toMap() }
        every { contains(any()) } answers { firstArg<String>() in stored }
        every { edit() } returns mockk(relaxed = true) {
            every { putBoolean(any(), any()) } answers { stored[firstArg()] = secondArg(); self as SharedPreferences.Editor }
            every { remove(any()) } answers { stored.remove(firstArg<String>()); self as SharedPreferences.Editor }
            every { commit() } returns true
        }
    }
    private val identity = mockk<IdentityRepository>(relaxed = true) { coEvery { getMyName() } returns "Astrid" }
    private val messages = mockk<MessageRepository>(relaxed = true)
    private val conversations = mockk<ConversationRepository>(relaxed = true) { every { observeBlocked(any()) } returns flowOf(false) }
    private val resend = mockk<ResendScheduler>(relaxed = true)
    private val sendMyName = SendMyNameUseCase(identity, messages, conversations, OwedNames.over(prefs), resend)

    @Test
    fun `it goes out once they have updated, also after a restart`() = runTest {
        coEvery { messages.sendProfile("old", "Astrid") } throws PrekeysMissingException("old")
        sendMyName("old")
        verify(timeout = 5_000) { resend.schedule() }
        assertEquals(setOf("old"), stored.keys)

        val restarted = SendMyNameUseCase(identity, messages, conversations, OwedNames.over(prefs), resend)
        assertTrue("still too old", restarted.sendOwed())
        coEvery { messages.sendProfile("old", "Astrid") } returns Unit
        assertFalse(restarted.sendOwed())
        assertTrue(stored.isEmpty())
        coVerify(exactly = 3) { messages.sendProfile("old", "Astrid") }
    }

    @Test
    fun `someone removed or blocked meanwhile gets none`() = runTest {
        stored["removed"] = true
        stored["blocked"] = true
        coEvery { identity.getContact("removed") } returns null
        every { conversations.observeBlocked("blocked") } returns flowOf(true)
        assertFalse(sendMyName.sendOwed())
        assertTrue(stored.isEmpty())
        coVerify(exactly = 0) { messages.sendProfile(any(), any()) }
    }
}
