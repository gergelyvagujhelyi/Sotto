package com.sotto.app.ui.chat

import androidx.compose.foundation.text.input.TextFieldState
import androidx.lifecycle.SavedStateHandle
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** A caption while it goes out with a photo. */
@OptIn(ExperimentalCoroutinesApi::class)
class CaptionsInFlightTest {
    private val saved = SavedStateHandle()
    private val composer = TextFieldState()
    private val process = MutableStateFlow(emptySet<Pair<Long, String>>())
    private val inFlight = CaptionsInFlight(saved, "k", composer, process)

    /** The message field after Android ended the app, with [stored] the captions the chat's photos have. */
    private suspend fun afterRestart(vararg stored: Pair<String, Long>): String {
        val field = TextFieldState()
        CaptionsInFlight(saved, "k", field, MutableStateFlow(emptySet())).restore { caption, started -> (caption to started) in stored }
        return field.text.toString()
    }

    @Test
    fun `it is forgotten when a photo took it`() = runTest {
        inFlight.start("see you at 8", 1)
        inFlight.arrived("see you at 8", 1)
        assertEquals("", afterRestart())
    }

    @Test
    fun `it comes back in front of what was typed since`() = runTest {
        inFlight.start("see you at 8", 1)
        composer.replaceText("next")
        inFlight.failed("see you at 8", 1)
        assertEquals("see you at 8\nnext", composer.text.toString())
        assertEquals("", afterRestart())
    }

    @Test
    fun `it comes back after the app was ended, in order, once`() = runTest {
        inFlight.start("one two\nthree", 1)
        inFlight.start("four", 2)
        assertEquals("one two\nthree\nfour", afterRestart())
        assertEquals("", afterRestart())
    }

    @Test
    fun `while its send goes on after Android cleared only the screen, it is waited for`() = runTest {
        inFlight.start("see you at 8", 1)
        val field = TextFieldState()
        var stored = false
        val again = SavedStateHandle(mapOf("k" to saved.get<ArrayList<String>>("k")))
        val restoring = launch { CaptionsInFlight(again, "k", field, process).restore { _, _ -> stored } }
        runCurrent()
        assertTrue(restoring.isActive)
        assertEquals("", field.text.toString())
        stored = true
        inFlight.arrived("see you at 8", 1)
        restoring.join()
        assertEquals("", field.text.toString())
    }

    @Test
    fun `not when its photo was stored before the app was ended`() = runTest {
        inFlight.start("went out", 1)
        inFlight.start("didn't", 2)
        assertEquals("didn't", afterRestart("went out" to 1L))
        assertEquals("", afterRestart())
    }
}
