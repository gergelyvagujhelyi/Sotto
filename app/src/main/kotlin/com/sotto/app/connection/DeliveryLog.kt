package com.sotto.app.connection

import android.content.Context
import androidx.core.content.edit
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What Settings > Diagnostics says about how messages left this phone and how pushes reached
 * it, for when a message came late: was it held on the sender's phone (a slow send there) or
 * by Google or Android on the way to this one (a late push)? And why a call that reached it
 * didn't ring. Times and numbers only; 0 = never.
 */
data class DeliveryLogState(
    /** When a message last took [DeliveryLog.SLOW_SEND_MS] or more to reach the relay, and how long. */
    val slowSendAt: Long = 0,
    val slowSendMs: Long = 0,
    /** When a send last went through on a fresh connection: its first try had no answer within 5 s, or failed. */
    val secondTryAt: Long = 0,
    /** The last push: when it came, how long after Google sent it (-1 unknown), lowered priority. */
    val pushAt: Long = 0,
    val pushDelayMs: Long = -1,
    val pushLowered: Boolean = false,
    /** The last push that came [DeliveryLog.LATE_PUSH_MS] or more after it was sent, or lowered. */
    val latePushAt: Long = 0,
    val latePushDelayMs: Long = -1,
    val latePushLowered: Boolean = false,
    /** Where the late push's time went and what the phone was like (null: not known, as for one kept before this was). */
    val latePushConditions: PushConditions? = null,
    /**
     * When a call's offer last reached this phone and didn't ring, and why; for [CallNotRung.CLOCK],
     * [callNotRungSkewMs] is how far its time was behind this phone's clock (negative: ahead).
     */
    val callNotRungAt: Long = 0,
    val callNotRung: CallNotRung? = null,
    val callNotRungSkewMs: Long = 0,
)

/** Why a call's offer that reached this phone didn't ring, where nothing else says so. */
enum class CallNotRung {
    /** The time in its call id was further from this phone's clock than the call manager accepts. */
    CLOCK,
    /** Unsigned, or a signature that didn't check out (or wasn't there). */
    SIGNATURE,
    /** The keys to check it with (all, the caller's new ones, or the ML-DSA one) weren't on the phone and couldn't be found. */
    NO_KEYS,
    /** Checking it failed some other way. */
    ERROR,
}

/** How long a push took from Google to this phone: -1 if Google gave no time; never below 0 (clocks differ a little). */
fun pushDelay(sentAt: Long, now: Long): Long = if (sentAt <= 0) -1 else (now - sentAt).coerceAtLeast(0)

/** Whether a push's delay or lowered priority makes it the last late push. */
fun isLatePush(delayMs: Long, lowered: Boolean): Boolean = lowered || delayMs >= DeliveryLog.LATE_PUSH_MS

/** Keeps [DeliveryLogState] on the phone (not secret: times and numbers). */
@Singleton
class DeliveryLog @Inject constructor(@ApplicationContext private val context: Context) {
    private val prefs by lazy { context.getSharedPreferences("delivery_log", Context.MODE_PRIVATE) }

    fun state(): DeliveryLogState = try {
        read()
    } catch (_: Exception) {
        DeliveryLogState() // Diagnostics still opens, these lines saying None
    }

    private fun read() = DeliveryLogState(
        slowSendAt = prefs.getLong(SLOW_SEND_AT, 0),
        slowSendMs = prefs.getLong(SLOW_SEND_MS_KEY, 0),
        secondTryAt = prefs.getLong(SECOND_TRY_AT, 0),
        pushAt = prefs.getLong(PUSH_AT, 0),
        pushDelayMs = prefs.getLong(PUSH_DELAY, -1),
        pushLowered = prefs.getBoolean(PUSH_LOWERED, false),
        latePushAt = prefs.getLong(LATE_PUSH_AT, 0),
        latePushDelayMs = prefs.getLong(LATE_PUSH_DELAY, -1),
        latePushLowered = prefs.getBoolean(LATE_PUSH_LOWERED, false),
        latePushConditions = PushConditions.decode(prefs.getString(LATE_PUSH_CONDITIONS, null)),
        callNotRungAt = prefs.getLong(CALL_NOT_RUNG_AT, 0),
        callNotRung = prefs.getString(CALL_NOT_RUNG, null)?.let { name -> CallNotRung.entries.firstOrNull { it.name == name } },
        callNotRungSkewMs = prefs.getLong(CALL_NOT_RUNG_SKEW, 0),
    )

    /**
     * The relay took our message [createdAt] (when the user sent it, on this phone's clock) now:
     * kept if that took [SLOW_SEND_MS] or more, but not past [MAX_SLOW_SEND_MS]. Both times are
     * this phone's, so its clock being off doesn't matter.
     */
    @Synchronized
    fun sent(createdAt: Long, now: Long = System.currentTimeMillis()) {
        val took = now - createdAt
        if (createdAt <= 0 || took < SLOW_SEND_MS || took > MAX_SLOW_SEND_MS) return
        quietly {
            prefs.edit {
                putLong(SLOW_SEND_AT, now)
                putLong(SLOW_SEND_MS_KEY, took)
            }
        }
    }

    /** A send went through on a fresh connection (KtorApiService's second try answered). */
    @Synchronized
    fun secondTryAnswered(now: Long = System.currentTimeMillis()) {
        quietly { prefs.edit { putLong(SECOND_TRY_AT, now) } }
    }

    /**
     * A push came now. [sentAt] is when Google says it was sent (its clock, so a phone clock that's
     * off shows here; most phones set theirs from the network); [lowered] if Android or Google
     * delivered it at lower priority than the relay asked for, which may hold it back.
     * [conditions]: where its time went and what the phone was like, read only for a late push
     * (they're shown only for that one, and reading them asks Android several times).
     * Written in the background (apply): Android writes it out before it stops the push's service.
     */
    fun push(
        sentAt: Long,
        lowered: Boolean,
        now: Long = System.currentTimeMillis(),
        conditions: () -> PushConditions? = { null },
    ) {
        val delay = pushDelay(sentAt, now)
        val late = isLatePush(delay, lowered)
        // Read outside the lock: it asks Android several times, and sends note theirs meanwhile.
        val encoded = if (late) (try { conditions() } catch (_: Exception) { null })?.encode() else null
        writePush(now, delay, lowered, late, encoded)
    }

    @Synchronized
    private fun writePush(now: Long, delay: Long, lowered: Boolean, late: Boolean, encoded: String?) {
        quietly { prefs.edit {
            putLong(PUSH_AT, now)
            putLong(PUSH_DELAY, delay)
            putBoolean(PUSH_LOWERED, lowered)
            if (late) {
                putLong(LATE_PUSH_AT, now)
                putLong(LATE_PUSH_DELAY, delay)
                putBoolean(LATE_PUSH_LOWERED, lowered)
                putString(LATE_PUSH_CONDITIONS, encoded)
            }
        } }
    }

    /**
     * A call's offer reached this phone now and doesn't ring, for [reason]; [skewMs]: how far the
     * time in its call id was behind this phone's clock, negative if ahead (for [CallNotRung.CLOCK]).
     */
    @Synchronized
    fun callNotRung(reason: CallNotRung, skewMs: Long = 0, now: Long = System.currentTimeMillis()) {
        quietly { prefs.edit {
            putLong(CALL_NOT_RUNG_AT, now)
            putString(CALL_NOT_RUNG, reason.name)
            putLong(CALL_NOT_RUNG_SKEW, skewMs)
        } }
    }

    /**
     * Diagnostics never gets in the way: these run as a message goes or a push comes, and a
     * line it couldn't write only shows as before.
     */
    private inline fun quietly(write: () -> Unit) {
        try {
            write()
        } catch (_: Exception) {
        }
    }

    companion object {
        /** A message this long from the user's tap to the relay's answer was slow (a working line takes well under 2 s). */
        const val SLOW_SEND_MS = 10_000L
        /**
         * Longer than this, the phone was offline or the user tapped an old failed message: not a
         * slow line, and it would hide the slow send someone asks about.
         */
        const val MAX_SLOW_SEND_MS = 60 * 60_000L
        /** A push this long after Google sent it was late (they usually take a second or two). */
        const val LATE_PUSH_MS = 30_000L
        /** Diagnostics shows what happened in the past week. */
        const val RECENT_MS = 7L * 24 * 60 * 60_000

        private const val SLOW_SEND_AT = "slow_send_at"
        private const val SLOW_SEND_MS_KEY = "slow_send_ms"
        private const val SECOND_TRY_AT = "second_try_at"
        private const val PUSH_AT = "push_at"
        private const val PUSH_DELAY = "push_delay"
        private const val PUSH_LOWERED = "push_lowered"
        private const val LATE_PUSH_AT = "late_push_at"
        private const val LATE_PUSH_DELAY = "late_push_delay"
        private const val LATE_PUSH_LOWERED = "late_push_lowered"
        private const val LATE_PUSH_CONDITIONS = "late_push_conditions"
        private const val CALL_NOT_RUNG_AT = "call_not_rung_at"
        private const val CALL_NOT_RUNG = "call_not_rung"
        private const val CALL_NOT_RUNG_SKEW = "call_not_rung_skew"
    }
}
