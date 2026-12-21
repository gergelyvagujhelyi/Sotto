package com.sotto.app.ui.chat

import android.net.Uri
import android.widget.Toast
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.sotto.app.data.repository.ReceiptManager
import com.sotto.app.domain.model.Contact
import com.sotto.app.domain.model.Conversation
import com.sotto.app.domain.repository.ConversationRepository
import com.sotto.app.domain.repository.IdentityRepository
import com.sotto.app.media.PhotoShrinker
import io.mockk.every
import io.mockk.justRun
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/**
 * A photo send refused before it starts (here: the contact is blocked) gives back its caption,
 * also when Android closed the chat during the check (#191).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RefusedPhotoSendTest {
    private val conversations = mockk<ConversationRepository>(relaxed = true)
    private val identity = mockk<IdentityRepository>(relaxed = true)
    private val receipts = mockk<ReceiptManager>(relaxed = true)
    /** Holds the "is the contact blocked?" answer, so the chat can be closed while the send waits for it. */
    private val blockedAnswer = CompletableDeferred<Boolean>()
    private val photo = mockk<Uri>()

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        ReturnedCaptions.clear()
        mockkStatic(Uri::class)
        every { Uri.parse("content://media/1") } returns photo
        every { photo.toString() } returns "content://media/1"
        every { photo.scheme } returns "content"
        mockkObject(PhotoShrinker)
        justRun { PhotoShrinker.claimPicked(any()) }
        justRun { PhotoShrinker.leavePicked(any()) }
        justRun { PhotoShrinker.releasePicked(any()) }
        every { identity.isPqcSession(any()) } returns false
        every { identity.observePqcSession(any()) } returns flowOf(false)
        // They sent us their name, so photos may go to them (canSendMedia).
        every { identity.observeContact("peer-1") } returns flowOf(mockk<Contact>(relaxed = true) { every { profileName } returns "Maja" })
        mockkStatic(Toast::class)
        every { Toast.makeText(any(), any<CharSequence>(), any()) } returns mockk(relaxed = true)
        every { receipts.observeUnseen(any()) } returns flowOf(0)
        every { conversations.observeBlocked(any()) } returns flow { emit(blockedAnswer.await()) }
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
            ),
        )
    }

    @After
    fun tearDown() {
        ReturnedCaptions.clear()
        unmockkAll()
        Dispatchers.resetMain()
    }

    /** A chat whose photo preview holds one picture, with "Hej" typed before it was picked. */
    private fun chat() = ChatViewModel(
        savedStateHandle = SavedStateHandle(
            mapOf(
                "conversationId" to "conv-1",
                "contactId" to "peer-1",
                "picked_pictures" to arrayListOf("content://media/1"), // PickedPictures.KEY
            ),
        ),
        messageRepository = mockk(relaxed = true),
        conversationRepository = conversations,
        identityRepository = identity,
        sendMessage = mockk(relaxed = true),
        receiptManager = receipts,
        sendMyName = mockk(relaxed = true),
        appContext = mockk(relaxed = true),
        webSocketClient = mockk(relaxed = true),
    ).apply { composer.replaceText("Hej") }

    @Test
    fun `refused in an open chat, the photo, caption and typed text go back`() {
        val chat = chat()
        chat.sendPhotos(caption = "Hej där")
        blockedAnswer.complete(true)

        assertEquals(listOf(photo), chat.picked.uris)
        assertEquals("Hej där", chat.picked.caption.text.toString())
        assertEquals("Hej", chat.composer.text.toString())
        assertNull(ReturnedCaptions.take("chat:conv-1"))
    }

    @Test
    fun `refused after Android closed the chat, the caption waits for it`() {
        val chat = chat()
        chat.sendPhotos(caption = "Hej där")
        chat.viewModelScope.cancel()
        blockedAnswer.complete(true)

        // With the field text it took, so a reopened chat whose saved field still holds "Hej" doesn't show it twice.
        assertEquals(ReturnedCaptions.Returned("Hej där", setOf("Hej")), ReturnedCaptions.takeReturned("chat:conv-1"))
        // The user still hears why the photo didn't go.
        verify(exactly = 1) { Toast.makeText(any(), any<CharSequence>(), any()) }
    }
}
