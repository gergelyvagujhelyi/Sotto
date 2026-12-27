package com.sotto.app.ui.chat

import com.sotto.app.domain.model.Message
import com.sotto.app.domain.model.MessageState
import kotlin.time.Instant
import kotlinx.datetime.LocalTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FloatingDayTest {
    private fun entry(id: String) = ChatRow.Entry(
        message = Message(
            id = id, conversationId = "c", senderId = "me", recipientId = "you", plaintext = id,
            state = MessageState.SENT, timestamp = Instant.fromEpochMilliseconds(0), isOutgoing = true,
        ),
        time = LocalTime(12, 0),
        groupedWithPrevious = false,
    )

    private val monday = ChatRow.DayHeader("Monday", "d:1")
    private val today = ChatRow.DayHeader("Today", "d:2")

    /** Index 0 is the newest: today's two messages, its label, Monday's two, its label, the notice. */
    private val rows = listOf(entry("t2"), entry("t1"), today, entry("m2"), entry("m1"), monday, ChatRow.EncryptionNotice)

    /** Rows 100 px high from [first] up, the topmost one starting at [top]. */
    private fun day(first: Int, last: Int, top: Int) = dayAtTop(
        rows, (first..last).map { RowOnScreen(it, top + (last - it) * 100) }, headerPadding = 14, pin = 8,
    )

    @Test
    fun `a day that began above the screen is found`() {
        assertEquals(DayAtTop(today, null), day(0, 1, top = -30))
    }

    @Test
    fun `the next day's label below is where it gives way`() {
        // Monday's last message is at the top, today's label under it.
        assertEquals(DayAtTop(monday, nextLabelTop = 84), day(0, 3, top = -30))
    }

    @Test
    fun `a label takes over once it reaches the pin`() {
        assertEquals(DayAtTop(today, null), day(0, 2, top = -6))
        assertEquals(DayAtTop(monday, nextLabelTop = 9), day(0, 2, top = -5))
    }

    @Test
    fun `nothing above the first day`() {
        assertNull(day(2, 6, top = 0))
        assertNull(day(2, 5, top = 0))
        assertNull(dayAtTop(emptyList(), emptyList(), 14, 8))
    }

    @Test
    fun `rows that just went away are skipped`() {
        assertNull(dayAtTop(rows.take(2), listOf(RowOnScreen(5, -20)), 14, 8))
    }
}
