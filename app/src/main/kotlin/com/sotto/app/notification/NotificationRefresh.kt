package com.sotto.app.notification

/**
 * Brings a chat's notification up to date after a message it lists is gone (unsent, or deleted
 * unread when its time ran out): posted again with what is still unread, or taken down when
 * nothing is. A chat without a notification gets none. Called inside a [NotificationTurn].
 *
 * [keepsLine]: it shows a line that is no stored message and still stands (a reaction, or an
 * unanswered request's "Wants to connect"), and is posted again with it even when nothing is
 * unread. [cancelledSince]: whether it was taken down since the refresh began.
 */
internal suspend fun refreshNotification(
    isShowing: () -> Boolean,
    anythingUnread: suspend () -> Boolean,
    post: suspend () -> Unit,
    cancel: () -> Unit,
    keepsLine: Boolean = false,
    cancelledSince: () -> Boolean = { false },
) {
    if (!isShowing()) return
    if (!keepsLine && !anythingUnread()) return cancel()
    post()
    // Opening a chat clears its unread count and then takes its notification down, outside any
    // turn. Had that happened since the first look, what was just posted would stay in the
    // shade for a chat that is open and read: it goes again. Nothing is unread by now; and the
    // notification was taken down, which is all there is to tell by when it keeps a line.
    if (cancelledSince() || (!keepsLine && !anythingUnread())) cancel()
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

/**
 * Whether a chat's notification counts as showing at [now], going by whether Android [listed]
 * it, when it was last posted ([postedAt]) and when Sotto last cancelled it ([cancelledAt]);
 * null: not since this process started, or forgotten. Android lists a notification a little
 * after the call that posts it ([justPosted]), and still lists one a little after the call that
 * cancels it: cancelled a moment ago and not posted since, it doesn't count, and a refresh in
 * that moment doesn't put it back.
 */
internal fun showsNow(listed: () -> Boolean, postedAt: Long?, cancelledAt: Long?, now: Long): Boolean {
    if (postedAt == null && justPosted(cancelledAt, now)) return false
    return listed() || justPosted(postedAt, now)
}

/** The id of the notification of the chat or group [chatId]. */
internal fun notificationIdOf(chatId: String): Int = chatId.hashCode() and Int.MAX_VALUE

/**
 * The chats and groups among [chatIds] whose notification Android lists ([shown]: how many unread
 * messages each was posted for, by notification id) and gives more unread messages than they
 * have now ([unreadNow]): something it lists was deleted (its time ran out, or the history limit
 * took it), and Sotto stopped before it brought the notification up to date. Fewer than they have
 * now is a message on its way into the notification, which posts it again itself.
 */
internal suspend fun outdatedNotifications(
    shown: Map<Int, Int>,
    chatIds: List<String>,
    unreadNow: suspend (String) -> Int,
): List<String> {
    if (shown.isEmpty()) return emptyList()
    return chatIds.filter { id -> shown[notificationIdOf(id)]?.let { posted -> unreadNow(id) < posted } == true }
}
