package com.sotto.app.ui.chat

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Captions a photo send gave back wait for their own chat's message field (#191). */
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
}
