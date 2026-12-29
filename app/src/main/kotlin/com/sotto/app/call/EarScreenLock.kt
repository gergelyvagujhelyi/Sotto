package com.sotto.app.call

import android.annotation.SuppressLint
import android.content.Context
import android.os.PowerManager
import com.sotto.app.domain.model.AudioRouteKind
import com.sotto.app.domain.model.CallDirection
import com.sotto.app.domain.model.CallState
import com.sotto.app.domain.model.CallStatus

/**
 * Whether the screen should go off at the ear: the call plays on the phone's own earpiece. Not
 * while an incoming call still rings, when its buttons have to be seen, and not on the
 * loudspeaker or a headset, when nobody holds the phone to their face.
 */
internal fun screenOffAtEar(state: CallState?): Boolean =
    state != null && !state.status.isOver &&
        !(state.direction == CallDirection.INCOMING && state.status == CallStatus.RINGING) &&
        state.audioRoute?.kind == AudioRouteKind.EARPIECE

/**
 * Has Android turn the screen (and its touch) off while something covers the phone's front, so a
 * cheek can't press Mute or End, and on again once it's uncovered. Held for as long as the call is
 * on the earpiece, whichever app is in front: the phone goes to the ear from there too.
 */
internal class EarScreenLock(private val context: Context) {
    private var lock: PowerManager.WakeLock? = null

    // No timeout: a call has no longest length, and Android drops the lock if the app dies.
    @SuppressLint("WakelockTimeout")
    fun set(on: Boolean) {
        if (on) {
            val lock = lock ?: create()?.also { lock = it } ?: return
            if (!lock.isHeld) lock.acquire()
        } else {
            // Still at the ear when the call ends: the screen stays off until the phone is moved away.
            lock?.takeIf { it.isHeld }?.release(PowerManager.RELEASE_FLAG_WAIT_FOR_NO_PROXIMITY)
        }
    }

    /** Null on a phone without a proximity sensor. */
    private fun create(): PowerManager.WakeLock? {
        val level = PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK
        val power = context.getSystemService(PowerManager::class.java) ?: return null
        if (!power.isWakeLockLevelSupported(level)) return null
        return power.newWakeLock(level, "Sotto:ear").apply { setReferenceCounted(false) }
    }
}
