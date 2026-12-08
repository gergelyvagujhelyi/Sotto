package com.sotto.app.notification

import org.junit.Assert.assertEquals
import org.junit.Test

/** When the "New messages" summary over the chats' notifications goes ([summaryStandsAlone]). */
class ChatSummaryTest {
    private val summary = 0x5C11
    private val chats = "chats"
    private fun alone(shown: List<Pair<Int, String?>>, gone: Set<Int> = emptySet()) =
        summaryStandsAlone(shown, gone, summary, chats)

    @Test
    fun `a notification cancelled a moment ago doesn't keep the summary, though Android still lists it`() {
        // Seen on the test phone: a request accepted from its card, its notification gone, and
        // "New messages" left in the shade with nothing under it.
        assertEquals(true, alone(listOf(summary to chats, 7 to chats), gone = setOf(7)))
    }

    @Test
    fun `another chat's notification keeps the summary`() {
        assertEquals(false, alone(listOf(summary to chats, 7 to chats, 8 to chats), gone = setOf(7)))
        assertEquals(false, alone(listOf(summary to chats, 8 to chats)))
    }

    @Test
    fun `what isn't a chat's notification doesn't keep it`() {
        // The connection's own notification has no group.
        assertEquals(true, alone(listOf(summary to chats, 99 to null, 98 to "calls")))
        assertEquals(true, alone(listOf(summary to chats)))
    }
}
