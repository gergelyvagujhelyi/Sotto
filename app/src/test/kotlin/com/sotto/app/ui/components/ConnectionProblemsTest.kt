package com.sotto.app.ui.components

import com.sotto.app.ui.components.ConnectionProblem.CONNECTING
import com.sotto.app.ui.components.ConnectionProblem.NO_INTERNET
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/** When the bar above the screens says that Sotto can't reach its relay. */
@OptIn(ExperimentalCoroutinesApi::class)
class ConnectionProblemsTest {
    private val connected = MutableStateFlow(false)
    private val online = MutableStateFlow(true)
    private val shown = mutableListOf<ConnectionProblem?>()

    private fun TestScope.open(): Job = backgroundScope.launch {
        connectionProblems(connected, online) { currentTime }.collect { shown += it }
    }.also { runCurrent() }

    private fun TestScope.after(ms: Long): ConnectionProblem? {
        advanceTimeBy(ms)
        runCurrent()
        return shown.last()
    }

    @Test
    fun `opening says nothing when it connects within the opening seconds`() = runTest {
        open()
        after(OPENING_GRACE_MS - 1)
        connected.value = true
        after(60_000)
        assertEquals(setOf(null), shown.toSet())
    }

    @Test
    fun `opening says Connecting once the opening seconds are over`() = runTest {
        open()
        assertEquals(null, after(OPENING_GRACE_MS - 1))
        assertEquals(CONNECTING, after(1))
        connected.value = true
        assertEquals(null, after(0))
    }

    @Test
    fun `coming back starts from nothing, however long Sotto was away`() = runTest {
        val first = open()
        assertEquals(CONNECTING, after(OPENING_GRACE_MS))
        first.cancel()
        after(600_000)
        shown.clear()
        open()
        assertEquals(listOf(null), shown)
        assertEquals(null, after(OPENING_GRACE_MS - 1))
        assertEquals(CONNECTING, after(1))
    }

    @Test
    fun `a connection lost in use shows after the short wait`() = runTest {
        connected.value = true
        open()
        after(60_000)
        connected.value = false
        assertEquals(null, after(GRACE_MS - 1))
        assertEquals(CONNECTING, after(1))
    }

    @Test
    fun `a connection lost just after opening still gets the opening seconds`() = runTest {
        connected.value = true
        open()
        after(1_000)
        connected.value = false
        assertEquals(null, after(OPENING_GRACE_MS - 1_001))
        assertEquals(CONNECTING, after(1))
    }

    @Test
    fun `no internet doesn't wait for the opening seconds, even with the socket still open`() = runTest {
        connected.value = true
        online.value = false
        open()
        assertEquals(null, after(GRACE_MS - 1))
        assertEquals(NO_INTERNET, after(1))
    }

    @Test
    fun `the bar only changes its text when the network comes back`() = runTest {
        online.value = false
        open()
        assertEquals(NO_INTERNET, after(GRACE_MS))
        shown.clear()
        online.value = true
        after(0)
        assertEquals(listOf(CONNECTING), shown)
    }

    @Test
    fun `a change of network while waiting doesn't start the wait over`() = runTest {
        connected.value = true
        open()
        after(60_000)
        connected.value = false
        after(1_000)
        online.value = false
        after(1_000)
        online.value = true
        assertEquals(null, after(999))
        assertEquals(CONNECTING, after(1))
    }
}
