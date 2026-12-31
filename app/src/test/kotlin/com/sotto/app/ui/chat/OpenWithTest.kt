package com.sotto.app.ui.chat

import androidx.lifecycle.SavedStateHandle
import com.sotto.app.domain.model.FileState
import com.sotto.app.domain.model.MediaKind
import com.sotto.app.domain.model.Message
import com.sotto.app.domain.model.MessageMedia
import com.sotto.app.domain.repository.MessageRepository
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class OpenWithTest {
    private val messages = mockk<MessageRepository>(relaxed = true)

    @Before
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun chat() = ChatViewModel(
        savedStateHandle = SavedStateHandle(mapOf("conversationId" to "conv-1", "contactId" to "peer-1")),
        messageRepository = messages,
        conversationRepository = mockk(relaxed = true),
        identityRepository = mockk(relaxed = true),
        sendMessage = mockk(relaxed = true),
        receiptManager = mockk(relaxed = true),
        sendMyName = mockk(relaxed = true),
        appContext = mockk(relaxed = true),
        webSocketClient = mockk(relaxed = true),
    )

    private fun video(state: FileState, outgoing: Boolean = true) = mockk<Message>(relaxed = true) {
        every { id } returns "m1"
        every { isOutgoing } returns outgoing
        every { media } returns MessageMedia(MediaKind.FILE, "video/mp4", fileState = state)
    }

    @Test
    fun `a video whose upload failed while it was watched is opened, not sent again`() {
        chat().onOpenWith(video(FileState.UNSENT))
        coVerify(exactly = 1) { messages.decryptFileForOpening("m1") }
        coVerify(exactly = 0) { messages.retryFile(any()) }
    }

    @Test
    fun `a tap on its bubble still sends it again`() {
        chat().onFileTap(video(FileState.UNSENT))
        coVerify(exactly = 1) { messages.retryFile("m1") }
    }

    @Test
    fun `a tap plays only a video that is on this phone`() {
        val ours = mapOf(FileState.UPLOADING to true, FileState.SENT to true, FileState.UNSENT to false)
        val theirs = mapOf(FileState.REMOTE to false, FileState.DOWNLOADING to false, FileState.DIRECT to false, FileState.GONE to false, FileState.READY to true)
        ours.forEach { (state, plays) -> assertEquals("ours, $state", plays, video(state).playsHere) }
        theirs.forEach { (state, plays) -> assertEquals("theirs, $state", plays, video(state, outgoing = false).playsHere) }
    }
}
