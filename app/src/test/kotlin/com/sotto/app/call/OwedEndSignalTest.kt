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
            io.mockk.every { getSharedPreferences(any(), android.content.Context.MODE_PRIVATE) } returns prefs
        }
        OwedEndSignals.forget(context)
        io.mockk.verifyOrder {
            editor.clear()
            editor.commit()
            editor.clear()
            editor.commit()
        }
        for (file in listOf("call_owed_signals", "group_call_owed_signals")) {
            io.mockk.verify { context.getSharedPreferences(file, android.content.Context.MODE_PRIVATE) }
        }
    }

    @Test
    fun `a group call's owed signal is read back for its own account and while it matters`() {
        val signal = com.sotto.app.data.remote.dto.CallSignalRequest("b", "group_call", "c.1", "x|y", "sig", "pq", "kem")
        val stored = "1000|me|" + kotlinx.serialization.json.Json.encodeToString(com.sotto.app.data.remote.dto.CallSignalRequest.serializer(), signal)
        assertEquals(1_000L to signal, decodeSealed(stored, "me", 2_000))
        assertNull(decodeSealed(stored, "someone else", 2_000))
        assertNull(decodeSealed(stored, "me", 1_001 + OWED_END_SIGNAL_TTL_MS))
        assertNull(decodeSealed(stored, "me", 999))
        assertNull(decodeSealed("1000|me|{", "me", 2_000))
    }
}
