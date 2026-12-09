package com.sotto.app.notification

/**
 * Brings a chat's notification up to date after a message it lists is gone (unsent, or deleted
 * unread when its time ran out): posted again with what is still unread, or taken down when
 * nothing is. A chat without a notification gets none. Called inside a [NotificationTurn].
 */
internal suspend fun refreshNotification(
    isShowing: () -> Boolean,
    anythingUnread: suspend () -> Boolean,
    post: suspend () -> Unit,
    cancel: () -> Unit,
) {
    if (!isShowing()) return
    if (!anythingUnread()) return cancel()
    post()
    // Opening a chat clears its unread count and then takes its notification down, outside any
    // turn. Had that happened since the first look, what was just posted would stay in the
    // shade for a chat that is open and read: nothing is unread by now, so it goes again.
    if (!anythingUnread()) cancel()
}

/** How long after it was posted a notification counts as showing whatever Android lists; see [justPosted]. */
internal const val JUST_POSTED_MS = 2_000L

/**
 * Whether a notification posted at [postedAt] (null: never) was posted a moment before [now],
 * both by a clock that only runs forward. Android lists a notification a little after the call
 * that posts it returns. Asked in that moment whether a chat's notification shows, it said no,
 * and a notification just posted with a message that had since disappeared kept its text.
 */
internal fun justPosted(postedAt: Long?, now: Long): Boolean =
    postedAt != null && now - postedAt in 0..JUST_POSTED_MS
