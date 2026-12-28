package com.sotto.app.call

import android.content.Context
import androidx.core.content.edit
import com.sotto.app.data.remote.dto.CallSignalRequest
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * A signal that ends a call (hangup, reject, busy), owed to the other phone until the relay has
 * it. [senderId]: the account that owes it; only that account ever sends it (one set up after
 * deleting the account mustn't, signed as itself, to the old account's contacts).
 */
internal data class OwedEndSignal(val callId: String, val peerId: String, val type: String, val since: Long, val senderId: String) {
    fun encode(): String = "$type|$peerId|$since|$senderId"

    companion object {
        fun decode(callId: String, value: String): OwedEndSignal? {
            val parts = value.split('|')
            if (parts.size != 4 || callId.isEmpty()) return null
            val since = parts[2].toLongOrNull() ?: return null
            if (parts[0].isEmpty() || parts[1].isEmpty() || parts[3].isEmpty()) return null
            return OwedEndSignal(callId, peerId = parts[1], type = parts[0], since = since, senderId = parts[3])
        }
    }
}

/**
 * The ones still worth sending at [now] (wall clock): younger than [OWED_END_SIGNAL_TTL_MS],
 * oldest first. Later than that the other phone has ended the call by itself, and the relay
 * would no longer keep the signal for it either. One from the future (the clock was set back)
 * is dropped too: its age can't be told.
 */
internal fun stillOwed(stored: Map<String, String>, now: Long): List<OwedEndSignal> =
    stored.mapNotNull { (callId, value) -> OwedEndSignal.decode(callId, value) }
        .filter { now - it.since in 0..OWED_END_SIGNAL_TTL_MS }
        .sortedBy { it.since }

/** Since when it's owed, and the signal; null if it isn't [senderId]'s, is too old, or can't be read. */
internal fun decodeSealed(value: String?, senderId: String, now: Long): Pair<Long, CallSignalRequest>? {
    val parts = value?.split('|', limit = 3)?.takeIf { it.size == 3 && it[1] == senderId } ?: return null
    val since = parts[0].toLongOrNull()?.takeIf { now - it in 0..OWED_END_SIGNAL_TTL_MS } ?: return null
    return runCatching { since to Json.decodeFromString<CallSignalRequest>(parts[2]) }.getOrNull()
}

internal const val OWED_END_SIGNAL_TTL_MS = 2 * 60_000L

/**
 * The signals that end a call, kept on disk from before the call is taken down until the relay
 * has them. Ending a call lets Android freeze or end the app (nothing of it is on screen, the
 * call's service stops), and the signal used to go out afterwards: lost with the app, it left
 * the other phone trying to reconnect for a minute (2026-12-12). What is still owed when the
 * app starts again goes out then ([CallManager]).
 */
@Singleton
class OwedEndSignals @Inject constructor(@ApplicationContext private val context: Context) {
    private val prefs by lazy { context.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
    private val sealed by lazy { context.getSharedPreferences(SEALED_PREFS, Context.MODE_PRIVATE) }
    private val sending = MutableStateFlow(0)

    /** How many are on their way now: the call's service keeps the app running until none is. */
    val inFlight: StateFlow<Int> = sending.asStateFlow()

    /** Kept before returning (on disk, not in the background): the app may end right after. */
    internal fun owe(signal: OwedEndSignal) {
        prefs.edit(commit = true) { putString(signal.callId, signal.encode()) }
    }

    internal fun paid(callId: String) {
        prefs.edit { remove(callId) }
    }

    /** What is still owed; the ones too old to matter are forgotten. */
    internal fun due(now: Long): List<OwedEndSignal> {
        val stored = prefs.all.mapNotNull { (k, v) -> (v as? String)?.let { k to it } }.toMap()
        val owed = stillOwed(stored, now)
        val stale = stored.keys - owed.map { it.callId }.toSet()
        if (stale.isNotEmpty()) prefs.edit { stale.forEach { remove(it) } }
        return owed
    }

    /** The same for a group call's: one for each member, already sealed and signed by [senderId]. */
    internal fun oweSealed(signal: CallSignalRequest, senderId: String, since: Long): String {
        val key = "${signal.callId}|${signal.recipientId}|${UUID.randomUUID()}"
        sealed.edit(commit = true) { putString(key, "$since|$senderId|${Json.encodeToString(signal)}") }
        return key
    }

    internal fun paidSealed(key: String) = sealed.edit { remove(key) }

    /** Those [senderId] still owes, oldest first, by their keys, with since when. What's too old, or another account's, is forgotten. */
    internal fun dueSealed(senderId: String, now: Long): List<Triple<String, Long, CallSignalRequest>> {
        val owed = sealed.all.mapNotNull { (key, value) -> decodeSealed(value as? String, senderId, now)?.let { Triple(key, it.first, it.second) } }
        val stale = sealed.all.keys - owed.map { it.first }.toSet()
        if (stale.isNotEmpty()) sealed.edit { stale.forEach { remove(it) } }
        return owed.sortedBy { it.second }
    }

    internal fun started() = sending.update { it + 1 }

    internal fun finished() = sending.update { (it - 1).coerceAtLeast(0) }

    companion object {
        private const val PREFS = "call_owed_signals"
        private const val SEALED_PREFS = "group_call_owed_signals"

        /**
         * Forgets every call ending still owed, on disk before returning: deleting the account
         * (the app ends right after). They name the old account's contacts, and a new account
         * set up within their two minutes would send them, signed as itself.
         */
        fun forget(context: Context) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit(commit = true) { clear() }
            context.getSharedPreferences(SEALED_PREFS, Context.MODE_PRIVATE).edit(commit = true) { clear() }
        }
    }
}

/**
 * When a reconnect of a call this phone no longer has is answered with a hangup: once per
 * call ("sender|callId") in [EVERY_MS], however many tries the other phone sends meanwhile
 * (it asks again after 1.5, 2, 3, 5 and 8 s); again after that, in case the first answer was
 * lost. At most [MAX] calls are remembered.
 */
internal class EndedCallAnswers {
    private val answeredAt = LinkedHashMap<String, Long>()

    fun answerDue(key: String, now: Long): Boolean {
        answeredAt.entries.removeAll { now - it.value >= EVERY_MS || it.value > now }
        if (answeredAt.containsKey(key)) return false
        answeredAt[key] = now
        while (answeredAt.size > MAX) answeredAt.remove(answeredAt.keys.first())
        return true
    }

    companion object {
        const val EVERY_MS = 5_000L
        const val MAX = 32
    }
}
