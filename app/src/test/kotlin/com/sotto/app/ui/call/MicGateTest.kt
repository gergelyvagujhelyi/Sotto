package com.sotto.app.ui.call

import androidx.compose.runtime.saveable.SaverScope
import com.sotto.app.ui.call.MicGate.Next
import com.sotto.app.ui.call.MicGate.Step
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A call without the microphone says so, and never starts by itself later. */
class MicGateTest {
    private val gate = MicGate()

    @Test
    fun `allowed already, the call goes on at once`() {
        assertEquals(Next.GO, gate.start(allowed = true))
        assertFalse(gate.waiting)
    }

    @Test
    fun `allowed when asked`() {
        ask()
        assertTrue(gate.waiting)
        assertTrue(gate.answered(granted = true))
        assertFalse(gate.waiting)
    }

    @Test
    fun `a second tap doesn't ask twice, and the answer still counts`() {
        ask()
        assertEquals(Next.WAIT, gate.start(allowed = false))
        assertTrue(gate.answered(granted = true))
    }

    @Test
    fun `Android is asked once per unlocking`() {
        assertEquals(Next.UNLOCK, gate.start(allowed = false))
        assertTrue(gate.unlocked())
        assertFalse(gate.unlocked())
    }

    @Test
    fun `not unlocked, Accept works again`() {
        gate.start(allowed = false)
        assertEquals(Next.UNLOCK, gate.start(allowed = false))
        gate.giveUp()
        assertFalse(gate.unlocked())
        assertEquals(Next.UNLOCK, gate.start(allowed = false))
    }

    @Test
    fun `a refusal is shown until it's allowed or closed`() {
        ask()
        assertFalse(gate.answered(granted = false))
        gate.resumed(allowed = false)
        assertEquals(Step.REFUSED, gate.step)
        gate.resumed(allowed = true)
        assertFalse(gate.waiting)
        // Nothing goes on by itself after that.
        assertFalse(gate.answered(granted = true))
    }

    @Test
    fun `given up, a late answer starts nothing`() {
        ask()
        gate.giveUp()
        assertFalse(gate.answered(granted = true))
    }

    private fun ask() {
        assertEquals(Next.UNLOCK, gate.start(allowed = false))
        assertTrue(gate.unlocked())
    }

    @Test
    fun `brought back only for the same call`() {
        val saved = listOf("call-1", Step.REFUSED.name)
        assertEquals(Step.REFUSED, MicGate.saver("call-1") { false }.restore(saved)!!.step)
        assertEquals(Step.IDLE, MicGate.saver("call-2") { false }.restore(saved)!!.step)
    }

    @Test
    fun `to place a call, it's kept while the phone is turned, not when the user leaves the screen`() {
        fun broughtBack(turning: Boolean): Step {
            val saver = MicGate.saver(null) { turning }
            val saved = with(saver) { SaverScope { true }.save(gate) }
            return saver.restore(saved!!)!!.step
        }
        ask()
        assertEquals(Step.ASKING, broughtBack(turning = true))
        assertEquals(Step.IDLE, broughtBack(turning = false))
    }
}
