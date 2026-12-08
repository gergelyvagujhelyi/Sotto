package com.sotto.app.ui.call

import org.junit.Assert.assertEquals
import org.junit.Test

/** The call timer counts seconds, then minutes, then hours: 3:00:45, never 180:45. */
class FormatElapsedTest {

    @Test
    fun secondsAndMinutes() {
        assertEquals("0:00", formatElapsed(0))
        assertEquals("0:42", formatElapsed(42_000))
        assertEquals("59:59", formatElapsed(3_599_000))
    }

    @Test
    fun hoursAfterAnHour() {
        assertEquals("1:00:00", formatElapsed(3_600_000))
        assertEquals("3:00:45", formatElapsed((180 * 60 + 45) * 1000L))
    }
}
