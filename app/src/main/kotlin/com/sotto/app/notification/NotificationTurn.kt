package com.sotto.app.notification

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Lets one chat notification be put together and shown at a time.
 *
 * A chat's notification is read from the database (the unread messages) and then posted, or
 * taken down when nothing is left to list. Incoming messages do that one after another. A
 * message that disappears unread is noticed by the sweep, on its own: between its reading and
 * its posting a new message could be stored and notified, and the sweep then posted what it had
 * read before, without that message, or took the new notification down.
 */
internal class NotificationTurn {
    private val lock = Mutex()

    /** Runs [block] once every earlier [take] has finished. Not to be called from inside [block]. */
    suspend fun <T> take(block: suspend () -> T): T = lock.withLock { block() }
}
