package com.sotto.app.notification

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationRefreshTest {
    private val did = mutableListOf<String>()

    /**
     * [unread]: what the database answers each time it is asked whether anything is unread.
     * [keepsLine]: it shows a reaction, or an unanswered request's "Wants to connect".
     * [cancelledWhilePosting]: the chat was opened (its notification taken down) as it was posted.
     */
    private suspend fun refresh(showing: Boolean, vararg unread: Boolean, keepsLine: Boolean = false, cancelledWhilePosting: Boolean = false) {
        val answers = ArrayDeque(unread.toList())
        var cancelled = false
        refreshNotification(
            isShowing = { showing },
            anythingUnread = { answers.removeFirst() },
            post = {
                did += "post"
                if (cancelledWhilePosting) cancelled = true
            },
            cancel = { did += "cancel" },
            keepsLine = keepsLine,
            cancelledSince = { cancelled },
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
    fun `a notification that shows a reaction stays for it with nothing unread left`() = runTest {
        // The reaction isn't stored: rebuilt from the unread messages alone, it went, and the
        // notification with it.
        refresh(showing = true, false, false, keepsLine = true)
        assertEquals(listOf("post"), did)
    }

    @Test
    fun `one that keeps a line goes when the chat is opened as it is posted`() = runTest {
        // Nothing was unread before or after: only the notification being taken down tells.
        refresh(showing = true, false, false, keepsLine = true, cancelledWhilePosting = true)
        assertEquals(listOf("post", "cancel"), did)
    }

    @Test
    fun `one taken down as it is posted goes again, whatever is unread`() = runTest {
        refresh(showing = true, true, true, cancelledWhilePosting = true)
        assertEquals(listOf("post", "cancel"), did)
    }

    @Test
    fun `one that keeps a line isn't made for a chat without a notification`() = runTest {
        refresh(showing = false, keepsLine = true)
        assertEquals(emptyList<String>(), did)
    }

    @Test
    fun `a kept reaction is listed again only with what it needs to be shown`() {
        val withWords = KeptReaction(at = 1, target = "m1", reactor = "bjorn", text = "Reacted ❤️", name = "Björn")
        val hidden = KeptReaction(at = 1, target = "m1", reactor = "bjorn", text = null, name = null)
        for (mode in com.sotto.app.domain.model.LockScreenPreviewMode.entries) assertTrue(withWords.listable(mode))
        // Kept while previews were hidden: no words, and none to show where they are shown.
        assertFalse(hidden.listable(com.sotto.app.domain.model.LockScreenPreviewMode.SHOW_ALL))
        assertTrue(hidden.listable(com.sotto.app.domain.model.LockScreenPreviewMode.HIDE_BODY))
        assertTrue(hidden.listable(com.sotto.app.domain.model.LockScreenPreviewMode.HIDE_ALL))
    }

    @Test
    fun `one cancelled a moment ago doesn't count as showing, though Android still lists it`() {
        // A group marked read, a chat opened: a refresh in that moment kept its reaction and put it back.
        assertFalse(showsNow({ true }, postedAt = null, cancelledAt = 10_000, now = 10_500))
        // Later, Android's list is what counts again.
        assertTrue(showsNow({ true }, postedAt = null, cancelledAt = 10_000, now = 10_001 + JUST_POSTED_MS))
        // Posted again since: it shows, listed or not.
        assertTrue(showsNow({ false }, postedAt = 10_200, cancelledAt = 10_000, now = 10_500))
        assertFalse(showsNow({ false }, postedAt = null, cancelledAt = null, now = 10_500))
        assertTrue(showsNow({ true }, postedAt = null, cancelledAt = null, now = 10_500))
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

    @Test
    fun `a notification that gives more unread messages than its chat has now is out of date`() = runTest {
        // Sotto stopped between deleting a message whose time ran out and its notification: the
        // notification still said 2, the chat had 1 left, and the deleted one's text stayed.
        val unread = mapOf("astrid" to 1, "bjorn" to 0, "cecilia" to 2, "dagny" to 3, "erik" to 0)
        val shown = mapOf(
            notificationIdOf("astrid") to 2, // one of its two is gone
            notificationIdOf("bjorn") to 1, // its only one is gone
            notificationIdOf("cecilia") to 2, // as posted
            notificationIdOf("dagny") to 2, // a message on its way in: its own post follows
        ) // erik: no notification
        val outdated = outdatedNotifications(shown, unread.keys.toList()) { unread.getValue(it) }
        assertEquals(listOf("astrid", "bjorn"), outdated)
    }

    @Test
    fun `with no chat notification in the shade nothing is read`() = runTest {
        val outdated = outdatedNotifications(emptyMap(), listOf("astrid")) { error("not to be asked") }
        assertEquals(emptyList<String>(), outdated)
    }

    @Test
    fun `a reaction's or a request's notification with nothing unread is as posted`() = runTest {
        // Posted for 0 unread ("Wants to connect", a reaction): nothing it lists is gone.
        val outdated = outdatedNotifications(mapOf(notificationIdOf("astrid") to 0), listOf("astrid")) { 0 }
        assertEquals(emptyList<String>(), outdated)
    }
}
