package com.sotto.app.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The call endings kept on disk until the relay has them: what is still worth sending. */
class OwedEndSignalTest {
    @Test
    fun `one kept reads back as it was`() {
        val owed = OwedEndSignal("call-1", "peer", "call_hangup", 1_000, senderId = "me")
        assertEquals(owed, OwedEndSignal.decode("call-1", owed.encode()))
    }

    @Test
    fun `what can't be read is dropped`() {
        assertNull(OwedEndSignal.decode("call-1", "call_hangup|peer|5"))
        assertNull(OwedEndSignal.decode("call-1", "call_hangup|peer|soon|me"))
        assertNull(OwedEndSignal.decode("call-1", "|peer|5|me"))
        assertNull(OwedEndSignal.decode("call-1", "call_hangup|peer|5|"))
        assertNull(OwedEndSignal.decode("", "call_hangup|peer|5|me"))
    }

    @Test
    fun `only the last two minutes' are still owed, oldest first`() {
        val now = 10 * 60_000L
        val stored = mapOf(
            "fresh" to "call_hangup|a|${now - 1_000}|me",
            "older" to "call_reject|b|${now - OWED_END_SIGNAL_TTL_MS}|me",
            "too old" to "call_hangup|c|${now - OWED_END_SIGNAL_TTL_MS - 1}|me",
            // The clock was set back since: its age can't be told.
            "from the future" to "call_hangup|d|${now + 5_000}|me",
            "broken" to "nonsense",
        )
        assertEquals(listOf("older", "fresh"), stillOwed(stored, now).map { it.callId })
    }

    @Test
    fun `deleting the account forgets every ending still owed, on disk at once`() {
        val editor = io.mockk.mockk<android.content.SharedPreferences.Editor>(relaxed = true)
        val prefs = io.mockk.mockk<android.content.SharedPreferences> { io.mockk.every { edit() } returns editor }
        val context = io.mockk.mockk<android.content.Context> {
            io.mockk.every { getSharedPreferences("call_owed_signals", android.content.Context.MODE_PRIVATE) } returns prefs
        }
        OwedEndSignals.forget(context)
        io.mockk.verifyOrder {
            editor.clear()
            editor.commit()
        }
    }
}
