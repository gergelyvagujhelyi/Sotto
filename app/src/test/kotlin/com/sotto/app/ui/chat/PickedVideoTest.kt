package com.sotto.app.ui.chat

import android.content.Context
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.text.input.TextFieldState
import androidx.lifecycle.SavedStateHandle
import com.sotto.app.media.VideoInfo
import com.sotto.app.media.VideoShrinker
import com.sotto.app.ui.text.UiText
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

class PickedVideoTest {
    private val composer = TextFieldState("Midsommar")
    private val video = mockk<Uri>()

    @Before
    fun setUp() {
        mockkObject(VideoShrinker)
        coEvery { VideoShrinker.read(any(), any()) } returns VideoInfo("v.mp4", 1_000, 0, 0)
        mockkStatic(Toast::class)
        every { Toast.makeText(any(), any<CharSequence>(), any()) } returns mockk(relaxed = true)
        ReturnedCaptions.clear()
    }

    @After
    fun tearDown() = unmockkAll()

    private fun TestScope.preview(scope: CoroutineScope) =
        PickedVideo(mockk<Context>(relaxed = true), SavedStateHandle(), scope, composer, "chat:c").also {
            it.choose(video)
            testScheduler.advanceUntilIdle()
        }

    private fun TestScope.chat() = CoroutineScope(StandardTestDispatcher(testScheduler) + Job())

    @Test
    fun `the text a sent video took is out of the message field while it's being sent`() = runTest {
        val picked = preview(chat())
        val sending = CompletableDeferred<Unit>()

        picked.send { _, _, _, _, _ ->
            sending.await()
            PickedVideo.Delivery(inChat = true, null)
        }
        advanceUntilIdle()
        assertEquals("", composer.text.toString())

        sending.complete(Unit)
        advanceUntilIdle()
        assertEquals("", composer.text.toString())
        assertNull(picked.uri)
    }

    @Test
    fun `a video that isn't sent stays in the preview, and its text goes back to the message field`() = runTest {
        val picked = preview(chat())

        picked.send { _, _, _, _, _ -> PickedVideo.Delivery(inChat = false, UiText.Plain("No room")) }
        advanceUntilIdle()

        assertEquals("Midsommar", composer.text.toString())
        assertEquals("Midsommar", picked.caption.text.toString())
        assertNotNull(picked.uri)
    }

    @Test
    fun `a video that fails after its chat was left gives its caption back`() = runTest {
        val scope = chat()
        val picked = preview(scope)
        val sending = CompletableDeferred<Unit>()
        picked.send { _, _, _, _, _ ->
            sending.await()
            PickedVideo.Delivery(inChat = false, null)
        }
        advanceUntilIdle()

        scope.cancel()
        sending.complete(Unit)
        advanceUntilIdle()

        assertEquals("Midsommar", ReturnedCaptions.take("chat:c"))
    }
}
