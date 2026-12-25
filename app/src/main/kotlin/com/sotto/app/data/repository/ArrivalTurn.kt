package com.sotto.app.data.repository

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * One at a time: a received 1:1 message being stored, counted and notified, and a message request
 * being accepted (#112). Accept caps the count at the messages stored and asks whether any is
 * unread before it takes the "Wants to connect" notification away; a message stored, counted or
 * notified between those steps kept an extra count, or alerted twice.
 *
 * Deleting a chat, rejecting a request, removing a contact and blocking take it too (#154): a
 * message is stored before all of that, and goes with it, or it comes after. What was looked up
 * about its sender before the turn may no longer hold then, so whoever makes a chat for a sender
 * in it asks again first whether they were blocked or removed meanwhile; without that, a message
 * that waited brings a rejected request back.
 *
 * Not reentrant: nothing that runs in it may take it again. Only local steps run in it
 * (the database, a received photo written to storage, the notification), never a wait on the
 * network. Fair: whoever asks first has it first.
 */
@Singleton
class ArrivalTurn @Inject constructor() {
    private val mutex = Mutex()

    suspend fun <T> take(block: suspend () -> T): T = mutex.withLock { block() }
}
