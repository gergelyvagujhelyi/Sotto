package com.sotto.app.notification

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Test

class NotificationTurnTest {
    /** What the database holds as unread, and what the notification shade shows for the chat. */
    private val unread = mutableListOf<String>()
    private var shown: List<String>? = null
    private val turn = NotificationTurn()

    /**
     * The sweep brings a notification up to date after an unread message disappeared: it reads
     * what is still unread, and then posts that (or takes the notification down). [between] runs
     * after its reading: where a message arriving just then gets every chance to go first.
     */
    private suspend fun refresh(between: suspend () -> Unit) = turn.take {
        val read = unread.toList()
        between()
        shown = read.ifEmpty { null }
    }

    /** A message arrives: it is stored, and the chat's notification is read up and posted. */
    private suspend fun arrive(text: String) {
        unread += text
        turn.take { shown = unread.toList() }
    }

    @Test
    fun `a notification read before a message arrived is not posted over that message's own`() = runTest {
        unread += "Äldre"
        shown = listOf("Borta", "Äldre") // the message that disappeared is still listed
        val hasRead = CompletableDeferred<Unit>()
        val arrived = CompletableDeferred<Unit>()

        val sweep = launch { refresh { hasRead.complete(Unit); withTimeoutOrNull(1_000) { arrived.await() } } }
        val message = launch { hasRead.await(); arrive("Ny"); arrived.complete(Unit) }
        joinAll(sweep, message)

        assertEquals(listOf("Äldre", "Ny"), shown)
    }

    @Test
    fun `a notification found empty before a message arrived doesn't take that message's own down`() = runTest {
        shown = listOf("Borta") // only the message that disappeared was unread
        val hasRead = CompletableDeferred<Unit>()
        val arrived = CompletableDeferred<Unit>()

        val sweep = launch { refresh { hasRead.complete(Unit); withTimeoutOrNull(1_000) { arrived.await() } } }
        val message = launch { hasRead.await(); arrive("Ny"); arrived.complete(Unit) }
        joinAll(sweep, message)

        assertEquals(listOf("Ny"), shown)
    }

    @Test
    fun `what a turn returns is passed on, and a turn that fails lets the next one in`() = runTest {
        assertEquals(3, turn.take { 3 })
        runCatching { turn.take { error("no such channel") } }
        assertEquals("next", turn.take { "next" })
    }
}
