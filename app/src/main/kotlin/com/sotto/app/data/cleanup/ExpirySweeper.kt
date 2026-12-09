package com.sotto.app.data.cleanup

import android.os.SystemClock
import android.util.Log
import com.sotto.app.data.local.dao.MessageDao
import com.sotto.app.data.media.FileDrop
import com.sotto.app.domain.repository.MessageRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Runs [MessageRepository.deleteExpiredMessages] while Sotto runs: disappearing messages once
 * they're due, what the history limit no longer keeps, decrypted copies of opened files after an
 * hour, groups' leftovers and media files whose message is gone.
 *
 * It ran every 30 seconds for as long as Sotto ran (with the background connection on, all the
 * time), media folders included, and almost always found nothing to do. Now it sweeps when the
 * next disappearing message or opened copy is due, at least once an hour, and each time Sotto
 * comes on screen. A timer stands still while the phone sleeps, so while something is waiting to
 * go it looks again at least every [PENDING_MAX_WAIT_MS], rather than once long after it was due;
 * and it looks each time the phone's screen comes on, when what fell due while it slept would
 * otherwise still show in the notification shade: it sweeps then if something is due by then (or
 * the hourly sweep is).
 */
@Singleton
class ExpirySweeper @Inject constructor(
    private val messageRepository: MessageRepository,
    private val messageDao: MessageDao,
    private val fileDrop: FileDrop,
) {
    /** When the last sweep started (elapsedRealtime: a clock that a change of the time can't move); null before the first. */
    private var lastSweep: Long? = null
    private var wasOnScreen = false
    /** How soon to try again something a sweep left overdue: doubles while sweeps keep failing. */
    private var retryMs = OVERDUE_RETRY_MS

    /**
     * Never returns. [onScreen]: Sotto is on screen (coming on screen sweeps). [screenOn]: changes
     * each time the phone's screen comes on or the phone is unlocked (it looks then whether a
     * sweep is due).
     */
    suspend fun run(onScreen: Flow<Boolean>, screenOn: Flow<Int>) {
        while (true) {
            try {
                combine(messageDao.observeNextExpiry().distinctUntilChanged(), fileDrop.openedCopies, onScreen, screenOn) { next, _, screen, _ -> next to screen }
                    .collectLatest { (nextExpiry, screen) ->
                        var force = screen && !wasOnScreen
                        wasOnScreen = screen
                        while (true) {
                            val next = listOfNotNull(nextExpiry, fileDrop.nextOpenedDue()).minOrNull()
                            if (force || sweepDue(System.currentTimeMillis(), SystemClock.elapsedRealtime(), next, lastSweep, retryMs)) {
                                force = false
                                val overdue = next != null && next < System.currentTimeMillis()
                                sweep()
                                // Still overdue after a sweep (one that failed): wait longer each time.
                                val stillDue = listOfNotNull(messageDao.nextExpiry(), fileDrop.nextOpenedDue()).minOrNull()
                                retryMs = if (overdue && stillDue != null && stillDue < System.currentTimeMillis()) {
                                    (retryMs * 2).coerceAtMost(PENDING_MAX_WAIT_MS)
                                } else {
                                    OVERDUE_RETRY_MS
                                }
                            }
                            delay(sweepWaitMs(System.currentTimeMillis(), SystemClock.elapsedRealtime(), next, lastSweep, retryMs))
                        }
                    }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The database couldn't be read: try again in a while rather than never.
                Log.w(TAG, "Expiry sweeps stopped: ${e.message}")
                delay(OVERDUE_RETRY_MS * 6)
            }
        }
    }

    private suspend fun sweep() {
        lastSweep = SystemClock.elapsedRealtime()
        // Whole: the rows it deletes change the next expiry, which starts the loop over.
        withContext(NonCancellable) {
            try {
                messageRepository.deleteExpiredMessages()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
    }

    private companion object {
        const val TAG = "ExpirySweeper"
    }
}

/** Swept at least this often: the history limit (counted in days), groups' leftovers, orphaned media. */
internal const val FULL_SWEEP_MS = 60 * 60_000L

/** While something is waiting to go, the longest wait between looks (see [ExpirySweeper]). */
internal const val PENDING_MAX_WAIT_MS = 5 * 60_000L

/** Something still there after a sweep (one that failed) is tried again after this long, then ever longer. */
internal const val OVERDUE_RETRY_MS = 5_000L

/**
 * Whether to sweep: the first time, something due ([nextDue], wall clock, has passed [nowWall]),
 * or an hour since the last sweep. [nowMono] and [lastSweep] are elapsedRealtime.
 */
internal fun sweepDue(nowWall: Long, nowMono: Long, nextDue: Long?, lastSweep: Long?, retryMs: Long = OVERDUE_RETRY_MS): Boolean {
    if (lastSweep == null) return true
    val since = nowMono - lastSweep
    return (nextDue != null && nextDue < nowWall && since >= retryMs) || since >= FULL_SWEEP_MS
}

/** How long to wait before looking again; see [sweepDue]. */
internal fun sweepWaitMs(nowWall: Long, nowMono: Long, nextDue: Long?, lastSweep: Long?, retryMs: Long = OVERDUE_RETRY_MS): Long {
    val since = lastSweep?.let { nowMono - it } ?: FULL_SWEEP_MS
    val hourly = FULL_SWEEP_MS - since
    // Deleted once it's past (expiresAt < now): a millisecond after it.
    val forDue = nextDue?.let {
        maxOf(it + 1 - nowWall, retryMs - since).coerceAtMost(PENDING_MAX_WAIT_MS)
    }
    return minOf(hourly, forDue ?: Long.MAX_VALUE).coerceAtLeast(1L)
}
