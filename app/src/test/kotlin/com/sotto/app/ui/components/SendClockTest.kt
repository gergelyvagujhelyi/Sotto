package com.sotto.app.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SendClockTest {
    private val writtenAt = 1_765_270_000_000L

    @Test
    fun `a send shows no clock for its first second`() {
        assertFalse(clockDue(writtenAt, writtenAt))
        assertFalse(clockDue(writtenAt, writtenAt + CLOCK_AFTER_MS - 1))
    }

    @Test
    fun `a send that has taken a second shows its clock`() {
        assertTrue(clockDue(writtenAt, writtenAt + CLOCK_AFTER_MS))
        assertTrue(clockDue(writtenAt, writtenAt + 60_000))
    }

    @Test
    fun `a send whose time is unknown shows its clock at once`() {
        assertTrue(clockDue(null, writtenAt))
    }

    @Test
    fun `the wait is what is left of the second`() {
        assertEquals(CLOCK_AFTER_MS, clockWait(writtenAt, writtenAt))
        assertEquals(400L, clockWait(writtenAt, writtenAt + CLOCK_AFTER_MS - 400))
        assertEquals(0L, clockWait(writtenAt, writtenAt + 5_000))
    }

    @Test
    fun `a phone clock that went back never makes the clock wait more than a second`() {
        assertFalse(clockDue(writtenAt, writtenAt - 3_600_000))
        assertEquals(CLOCK_AFTER_MS, clockWait(writtenAt, writtenAt - 3_600_000))
    }
}
