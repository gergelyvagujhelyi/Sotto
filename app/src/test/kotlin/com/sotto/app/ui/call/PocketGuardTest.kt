package com.sotto.app.ui.call

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PocketGuardTest {
    private val covered = MutableStateFlow<Boolean?>(null)

    @Test
    fun `in the hand the buttons work after a moment`() = runTest {
        val waiting = launch { untilUncovered(covered).first() }
        runCurrent()
        covered.value = false
        advanceTimeBy(UNCOVERED_MS - 1)
        assertTrue(waiting.isActive)
        advanceTimeBy(2)
        assertFalse(waiting.isActive)
    }

    @Test
    fun `an old far reading before the real near one doesn't unlock them`() = runTest {
        val waiting = launch { untilUncovered(covered).first() }
        runCurrent()
        covered.value = false
        advanceTimeBy(100)
        covered.value = true
        advanceTimeBy(60_000)
        assertTrue(waiting.isActive)
        // Taken out of the pocket.
        covered.value = false
        advanceTimeBy(UNCOVERED_MS + 1)
        assertFalse(waiting.isActive)
    }

    @Test
    fun `a sensor that says nothing blocks nothing for long`() = runTest {
        val waiting = launch { untilUncovered(covered).first() }
        advanceTimeBy(NO_READING_MS - 1)
        assertTrue(waiting.isActive)
        advanceTimeBy(2)
        assertFalse(waiting.isActive)
    }

    @Test
    fun `the front counts as covered below its far reading`() {
        assertTrue(isCovered(distance = 0f, farthest = 8f))
        assertFalse(isCovered(distance = 8f, farthest = 8f))
        // Sensors that only know near and far, and one that measures farther than 5 cm.
        assertTrue(isCovered(distance = 0f, farthest = 1f))
        assertFalse(isCovered(distance = 1f, farthest = 1f))
        assertFalse(isCovered(distance = 6f, farthest = 100f))
    }
}
