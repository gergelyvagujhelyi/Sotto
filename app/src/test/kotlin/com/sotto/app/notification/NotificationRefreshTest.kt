package com.sotto.app.notification

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationRefreshTest {
    private val did = mutableListOf<String>()

    /** [unread]: what the database answers each time it is asked whether anything is unread. */
    private suspend fun refresh(showing: Boolean, vararg unread: Boolean) {
        val answers = ArrayDeque(unread.toList())
        refreshNotification(
            isShowing = { showing },
            anythingUnread = { answers.removeFirst() },
            post = { did += "post" },
            cancel = { did += "cancel" },
        )
    }

    @Test
    fun `a chat without a notification gets none`() = runTest {
        refresh(showing = false)
        assertEquals(emptyList<String>(), did)
    }

    @Test
    fun `with nothing unread left the notification goes`() = runTest {
        refresh(showing = true, false)
        assertEquals(listOf("cancel"), did)
    }

    @Test
    fun `with something unread left it is posted again`() = runTest {
        refresh(showing = true, true, true)
        assertEquals(listOf("post"), did)
    }

    @Test
    fun `a chat opened while its notification was being posted has it taken down again`() = runTest {
        // Opening a chat clears its unread count and takes its notification down, outside the turn:
        // one posted just after that would stay in the shade for a chat that is open and read.
        refresh(showing = true, true, false)
        assertEquals(listOf("post", "cancel"), did)
    }

    @Test
    fun `a notification posted a moment ago counts as showing, whatever Android lists yet`() {
        assertTrue(justPosted(postedAt = 10_000, now = 10_000))
        assertTrue(justPosted(postedAt = 10_000, now = 10_000 + JUST_POSTED_MS))
        assertFalse(justPosted(postedAt = 10_000, now = 10_001 + JUST_POSTED_MS))
        assertFalse(justPosted(postedAt = null, now = 10_000))
        // Never by a time that lies ahead.
        assertFalse(justPosted(postedAt = 10_000, now = 9_999))
    }
}
