package com.sotto.app.notification

import org.junit.Assert.assertEquals
import org.junit.Test

/** When the "New messages" summary over the chats' notifications goes ([summaryStandsAlone]). */
class ChatSummaryTest {
    private val summary = ShownNotification(0x5C11, "chats", postedAt = 1_000)
    private fun chat(id: Int, postedAt: Long = 1_000) = ShownNotification(id, "chats", postedAt)
    private fun alone(shown: List<ShownNotification>, gone: List<ShownNotification> = emptyList()) =
        summaryStandsAlone(shown, gone, summary.id, "chats")

    @Test
    fun `a notification cancelled a moment ago doesn't keep the summary, though Android still lists it`() {
        // Seen on the test phone: a request accepted from its card, its notification gone, and
        // "New messages" left in the shade with nothing under it.
        assertEquals(true, alone(listOf(summary, chat(7)), gone = listOf(chat(7))))
    }

    @Test
    fun `one posted anew under a cancelled one's id keeps the summary`() {
        // A message that came between the cancel and the look at the list: the same chat, the
        // same id, posted later.
        assertEquals(false, alone(listOf(summary, chat(7, postedAt = 2_000)), gone = listOf(chat(7))))
    }

    @Test
    fun `another chat's notification keeps the summary`() {
        assertEquals(false, alone(listOf(summary, chat(7), chat(8)), gone = listOf(chat(7))))
        assertEquals(false, alone(listOf(summary, chat(8))))
    }

    @Test
    fun `a notification posted a moment ago puts off the summary's cancel, though Android may not list it yet`() {
        // Android takes the notifications under a summary with it: one being posted went too.
        assertEquals(true, postedJustNow(mapOf(summary.id to 9_000L, 7 to 9_000L), summary.id, now = 10_000, emptyList(), wallNow = WALL))
        assertEquals(false, postedJustNow(mapOf(summary.id to 9_000L, 7 to 9_000L - JUST_POSTED_MS), summary.id, now = 10_000, emptyList(), wallNow = WALL))
        // The summary itself never does.
        assertEquals(false, postedJustNow(mapOf(summary.id to 10_000L), summary.id, now = 10_000, emptyList(), wallNow = WALL))
    }

    @Test
    fun `one Android lists already doesn't put it off`() {
        // A missed call posted a second ago and listed: before, it kept a summary over nothing for
        // the rest of its moment. Posted at 9_000 elapsed = WALL - 1_000 by the wall clock.
        val listed = listOf(summary, chat(7, postedAt = WALL - 1_000 + 3))
        assertEquals(false, postedJustNow(mapOf(7 to 9_000L), summary.id, now = 10_000, listed, wallNow = WALL))
        // Listed as posted before that post (an earlier one under its id): this one isn't listed yet.
        val earlier = listOf(summary, chat(7, postedAt = WALL - 5_000))
        assertEquals(true, postedJustNow(mapOf(7 to 9_000L), summary.id, now = 10_000, earlier, wallNow = WALL))
        // Another one listed doesn't count for it.
        assertEquals(true, postedJustNow(mapOf(7 to 9_000L), summary.id, now = 10_000, listOf(summary, chat(8, postedAt = WALL)), wallNow = WALL))
    }

    private companion object {
        /** The wall clock (System.currentTimeMillis) at now = 10_000 elapsed. */
        const val WALL = 1_765_000_000_000L
    }

    @Test
    fun `notifications taken with a deleted channel don't keep the summary`() {
        // A sound change deletes the old channel, and its notifications with it.
        val onOld = ShownNotification(7, "chats", 1_000, channel = "messages_2")
        assertEquals(true, alone(listOf(summary, onOld), gone = listOf(onOld)))
    }

    @Test
    fun `what isn't a chat's notification doesn't keep it`() {
        // The connection's own notification has no group.
        assertEquals(true, alone(listOf(summary, ShownNotification(99, null, 1_000), ShownNotification(98, "calls", 1_000))))
        assertEquals(true, alone(listOf(summary)))
    }
}
