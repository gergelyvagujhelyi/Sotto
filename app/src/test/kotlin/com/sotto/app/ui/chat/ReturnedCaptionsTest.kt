package com.sotto.app.ui.chat

import org.junit.After
import androidx.compose.foundation.text.input.TextFieldState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Captions a photo send gave back wait for their own chat's message field (#191). */
@OptIn(ExperimentalCoroutinesApi::class)
class ReturnedCaptionsTest {
    @After
    fun forget() {
        ReturnedCaptions.clear()
    }

    @Test
    fun `a caption waits for its own chat and is taken once`() {
        val generation = ReturnedCaptions.generation()
        ReturnedCaptions.giveBack("chat:a", "hello", generation)
        assertNull(ReturnedCaptions.take("chat:b"))
        assertEquals("hello", ReturnedCaptions.take("chat:a"))
        assertNull(ReturnedCaptions.take("chat:a"))
    }

    @Test
    fun `a later caption goes in front of one still held`() {
        val generation = ReturnedCaptions.generation()
        ReturnedCaptions.giveBack("group:g", "first", generation)
        ReturnedCaptions.giveBack("group:g", "second", generation)
        assertEquals("second" + 10.toChar() + "first", ReturnedCaptions.take("group:g"))
    }

    @Test
    fun `an empty caption is not held`() {
        ReturnedCaptions.giveBack("chat:a", "", ReturnedCaptions.generation())
        assertNull(ReturnedCaptions.take("chat:a"))
    }

    @Test
    fun `a wipe clears held captions and rejects a late return`() {
        val oldGeneration = ReturnedCaptions.generation()
        ReturnedCaptions.giveBack("chat:a", "hello", oldGeneration)
        ReturnedCaptions.clear()
        ReturnedCaptions.giveBack("chat:a", "late caption", oldGeneration)
        assertNull(ReturnedCaptions.take("chat:a"))
    }

    @Test
    fun `a returned caption that holds the field's text replaces it`() = runTest(UnconfinedTestDispatcher()) {
        // Android saved the field with "Hej" before the send took it into the caption.
        val field = TextFieldState("Hej")
        backgroundScope.launch { field.takeReturnedCaptions("chat:a") }
        ReturnedCaptions.giveBack("chat:a", "Hej där", ReturnedCaptions.generation())
        assertEquals("Hej där", field.text.toString())
    }

    @Test
    fun `a returned caption goes in front of other text in the field`() = runTest(UnconfinedTestDispatcher()) {
        val field = TextFieldState("Vi ses")
        backgroundScope.launch { field.takeReturnedCaptions("chat:a") }
        ReturnedCaptions.giveBack("chat:a", "Hej där", ReturnedCaptions.generation())
        assertEquals("Hej där\nVi ses", field.text.toString())
    }

    @Test
    fun `words typed since the send stay, even ones found inside the caption`() = runTest(UnconfinedTestDispatcher()) {
        // "ok" is inside "Look at this", but it wasn't where the caption started.
        val field = TextFieldState("ok")
        backgroundScope.launch { field.takeReturnedCaptions("chat:a") }
        ReturnedCaptions.giveBack("chat:a", "Look at this", ReturnedCaptions.generation())
        assertEquals("Look at this\nok", field.text.toString())
    }
}
