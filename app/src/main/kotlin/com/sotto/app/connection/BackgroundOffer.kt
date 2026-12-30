package com.sotto.app.connection

import android.content.Context
import androidx.core.content.edit
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/** What the chat list's card says: [Plain] the offer, [Late] with the delay that was noticed. */
sealed interface BackgroundOffer {
    data object Plain : BackgroundOffer
    data class Late(val minutes: Int) : BackgroundOffer
}

/** Notifications Android doesn't show: all of Sotto's, or one kind. In the order the chat list's card says them. */
enum class NotificationsOff { ALL, CALLS, MESSAGES }

/** The one of [off] the chat list's card is about: the first the user hasn't said "Not now" to. */
fun notificationsCard(off: Set<NotificationsOff>, state: BackgroundOfferState): NotificationsOff? =
    if (!state.known) null else NotificationsOff.entries.firstOrNull { it in off && it !in state.notificationsDismissed }

/** What the offer depends on, besides whether Android restricts Sotto: kept in [BackgroundOfferStore]. */
data class BackgroundOfferState(
    /** When the user last said "Not now"; 0 if never. */
    val dismissedAt: Long = 0,
    /** When a message was last noticed to have arrived late; 0 if never. */
    val lateAt: Long = 0,
    val lateMinutes: Int = 0,
    /** "Not now" to turning these notifications on, since they were last seen on. */
    val notificationsDismissed: Set<NotificationsOff> = emptySet(),
    /** False until it's been read from the phone: a card dismissed earlier must not flash at the start. */
    val known: Boolean = true,
)

/**
 * A message that waited on the relay this long before the phone fetched it arrived late: very
 * likely Android (or the phone maker's battery saver) held Sotto back, though a phone that was
 * off or offline looks the same. Measured on the relay's clock (its arrival time against the
 * relay's Date header when fetched), so a wrong phone clock doesn't count. A debug build
 * notices a minute, to test it.
 */
object LateDelivery {
    val THRESHOLD_MS: Long = if (com.sotto.app.BuildConfig.DEBUG) 60_000L else 10L * 60_000
    /** A delay counts for the card this long after it was noticed. */
    const val RECENT_MS = 24L * 60 * 60_000
    /** After "Not now", a delay brings the card back no sooner than this. */
    const val QUIET_MS = 7L * 24 * 60 * 60_000
}

/**
 * Whether the chat list offers to let Sotto run in the background, and how: only while Android
 * restricts it. Until the user says "Not now" it's offered, naming a recent delay if one was
 * noticed. After "Not now" only a delay noticed since brings it back, a week later at the earliest.
 */
fun backgroundOffer(restricted: Boolean, state: BackgroundOfferState, now: Long): BackgroundOffer? {
    if (!restricted) return null
    val recentLate = state.lateAt > 0 && now - state.lateAt <= LateDelivery.RECENT_MS && state.lateAt > state.dismissedAt
    return when {
        state.dismissedAt == 0L -> if (recentLate) BackgroundOffer.Late(state.lateMinutes) else BackgroundOffer.Plain
        recentLate && now - state.dismissedAt >= LateDelivery.QUIET_MS -> BackgroundOffer.Late(state.lateMinutes)
        else -> null
    }
}

/** Keeps [BackgroundOfferState] on the phone (not secret: two times and a number). */
@Singleton
class BackgroundOfferStore @Inject constructor(@ApplicationContext context: Context) {
    // Read off the main thread: this is made at app start (MessageRepositoryImpl), and the card
    // needs it only once the chat list shows.
    private val prefs by lazy { context.getSharedPreferences("background_offer", Context.MODE_PRIVATE) }
    private val _state = MutableStateFlow(BackgroundOfferState(known = false))
    val state: StateFlow<BackgroundOfferState> = _state.asStateFlow()

    init {
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch { load() }
    }

    @Synchronized
    private fun load() {
        _state.value = read()
    }

    private fun read() = BackgroundOfferState(
        dismissedAt = prefs.getLong(DISMISSED_AT, 0),
        lateAt = prefs.getLong(LATE_AT, 0),
        lateMinutes = prefs.getInt(LATE_MINUTES, 0),
        notificationsDismissed = NotificationsOff.entries.filterTo(mutableSetOf()) { prefs.getBoolean(dismissedKey(it), false) },
    )

    /** "Not now". */
    @Synchronized
    fun dismiss(now: Long = System.currentTimeMillis()) {
        prefs.edit { putLong(DISMISSED_AT, now) }
        _state.value = read()
    }

    /** "Not now" on the card about notifications. */
    @Synchronized
    fun dismissNotifications(off: NotificationsOff) {
        prefs.edit { putBoolean(dismissedKey(off), true) }
        _state.value = read()
    }

    /**
     * Only [off] are off now: another one turned off later, the card says so again. Writes only
     * when there's something to forget. With all of them off, nothing is known of the single kinds.
     */
    @Synchronized
    fun notificationsSeen(off: Set<NotificationsOff>) {
        val on = _state.value.notificationsDismissed.filter { it !in off && NotificationsOff.ALL !in off }
        if (on.isEmpty()) return
        prefs.edit { on.forEach { putBoolean(dismissedKey(it), false) } }
        _state.value = read()
    }

    /** A fetched message had waited [delayMs] on the relay (only called past the threshold). */
    @Synchronized
    fun noticedLate(delayMs: Long, now: Long = System.currentTimeMillis()) {
        prefs.edit {
            putLong(LATE_AT, now)
            putInt(LATE_MINUTES, (delayMs / 60_000).toInt().coerceAtLeast(1))
        }
        _state.value = read()
    }

    private companion object {
        const val DISMISSED_AT = "dismissed_at"
        const val LATE_AT = "late_at"
        const val LATE_MINUTES = "late_minutes"

        fun dismissedKey(off: NotificationsOff) = when (off) {
            NotificationsOff.ALL -> "notifications_dismissed"
            NotificationsOff.CALLS -> "notifications_dismissed_calls"
            NotificationsOff.MESSAGES -> "notifications_dismissed_messages"
        }
    }
}
