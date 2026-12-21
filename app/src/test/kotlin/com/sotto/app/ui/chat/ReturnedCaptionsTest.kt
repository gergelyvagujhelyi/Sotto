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

    /** The field holds [field]; a send that took [took] out of it gives back [caption]. What the field ends up with. */
    private fun returnInto(field: String, caption: String, took: String = ""): String {
        val state = TextFieldState(field)
        runTest(UnconfinedTestDispatcher()) {
            backgroundScope.launch { state.takeReturnedCaptions("chat:a") }
            ReturnedCaptions.giveBack("chat:a", caption, ReturnedCaptions.generation(), took)
        }
        return state.text.toString()
    }

    @Test
    fun `a field Android saved with the text the send took gets the caption in its place`() {
        assertEquals("Hej där", returnInto(field = "Hej", caption = "Hej där", took = "Hej"))
    }

    @Test
    fun `also when the caption was edited around that text`() {
        assertEquals("Titta! Hej", returnInto(field = "Hej", caption = "Titta! Hej", took = "Hej"))
    }

    @Test
    fun `words typed since the send stay after the caption`() {
        assertEquals("Hej där\nVi ses", returnInto(field = "Vi ses", caption = "Hej där", took = "Hej"))
    }

    @Test
    fun `words typed since stay even when the caption contains them`() {
        // "ok" is inside "Look at this", but the send didn't take it out of the field.
        assertEquals("Look at this\nok", returnInto(field = "ok", caption = "Look at this"))
    }

    @Test
    fun `a wipe forgets what the sends took`() {
        val generation = ReturnedCaptions.generation()
        ReturnedCaptions.giveBack("chat:a", "Hej där", generation, "Hej")
        ReturnedCaptions.clear()
        ReturnedCaptions.giveBack("chat:a", "Hej", ReturnedCaptions.generation())
        assertEquals(ReturnedCaptions.Returned("Hej", emptySet()), ReturnedCaptions.takeReturned("chat:a"))
    }

    @Test
    fun `a caption took the field's text only where it stands as whole words`() {
        assertEquals("Hej", tookDraft("Hej", "Titta! Hej"))
        assertEquals("Hej", tookDraft("Hej", "Hej där"))
        assertEquals("ses i morgon", tookDraft("ses i morgon", "Vi ses i morgon!"))
        assertEquals("", tookDraft("ok", "Look at this"))
        assertEquals("", tookDraft("Hej", "Hejsan"))
        assertEquals("", tookDraft("", "Hej"))
    }

    @Test
    fun `text rewritten out of the caption stays in the field`() {
        // The preview started with "ok", the user rewrote it to "Look at this": the send didn't take "ok".
        assertEquals("Look at this\nok", returnInto(field = "ok", caption = "Look at this", took = tookDraft("ok", "Look at this")))
    }
}
