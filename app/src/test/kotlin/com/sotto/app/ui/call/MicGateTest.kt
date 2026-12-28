package com.sotto.app.ui.call

import com.sotto.app.ui.call.MicGate.Step
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A call without the microphone says so, and goes on only while the user still waits for it. */
class MicGateTest {
    private val gate = MicGate()

    @Test
    fun `allowed already, the call goes on at once`() {
        assertTrue(gate.start(allowed = true))
        assertFalse(gate.waiting)
    }

    @Test
    fun `allowed when asked`() {
        assertFalse(gate.start(allowed = false))
        assertTrue(gate.waiting)
        assertTrue(gate.answered(granted = true))
        assertFalse(gate.waiting)
    }

    @Test
    fun `a refusal is shown, also one Android gives without asking`() {
        gate.start(allowed = false)
        assertFalse(gate.answered(granted = false))
        assertEquals(Step.REFUSED, gate.step)
        // The screen is in front again after Android's question.
        assertFalse(gate.resumed(allowed = false, now = 0))
        assertEquals(Step.REFUSED, gate.step)
    }

    @Test
    fun `allowed in the settings, the call goes on`() {
        refuse()
        gate.openedSettings(now = 1_000)
        assertTrue(gate.resumed(allowed = true, now = 20_000))
        assertFalse(gate.waiting)
    }

    @Test
    fun `back from the settings without it, it's still shown`() {
        refuse()
        gate.openedSettings(now = 1_000)
        assertFalse(gate.resumed(allowed = false, now = 20_000))
        assertEquals(Step.REFUSED, gate.step)
    }

    @Test
    fun `long after, or allowed some other way, no call starts by itself`() {
        refuse()
        gate.openedSettings(now = 1_000)
        assertFalse(gate.resumed(allowed = true, now = 1_001 + MicGate.RETURN_MS))
        assertFalse(gate.waiting)
        refuse()
        assertFalse(gate.resumed(allowed = true, now = 2_000))
        assertFalse(gate.waiting)
    }

    @Test
    fun `given up, a late answer starts nothing`() {
        gate.start(allowed = false)
        gate.giveUp()
        assertFalse(gate.answered(granted = true))
        assertFalse(gate.resumed(allowed = true, now = 0))
    }

    private fun refuse() {
        gate.start(allowed = false)
        gate.answered(granted = false)
    }
}
