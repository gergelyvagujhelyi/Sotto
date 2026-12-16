package com.sotto.app.ui.chat

import androidx.compose.foundation.text.input.TextFieldState
import androidx.lifecycle.SavedStateHandle
import org.junit.Assert.assertEquals
import org.junit.Test

/** The message field's text while it goes out as a photo's caption. */
class TextInFlightTest {
    private val saved = SavedStateHandle()
    private val composer = TextFieldState("see you at 8")
    private val inFlight = TextInFlight(saved, "k", composer)

    /** The chat after Android ended the app: what was saved, and an empty field. */
    private fun afterRestart() = TextFieldState().also { TextInFlight(saved, "k", it) }.text.toString()

    @Test
    fun `it leaves the field at once and is forgotten when a photo took it`() {
        inFlight.take("see you at 8")
        assertEquals("", composer.text.toString())
        inFlight.arrived("see you at 8")
        assertEquals("", afterRestart())
    }

    @Test
    fun `it comes back in front of what was typed since`() {
        inFlight.take("see you at 8")
        composer.replaceText("next")
        inFlight.failed("see you at 8")
        assertEquals("see you at 8\nnext", composer.text.toString())
        assertEquals("", afterRestart())
    }

    @Test
    fun `it comes back after the app was ended, in order, once`() {
        inFlight.take("one")
        inFlight.take("two")
        assertEquals("one\ntwo", afterRestart())
        assertEquals("", afterRestart())
    }
}
