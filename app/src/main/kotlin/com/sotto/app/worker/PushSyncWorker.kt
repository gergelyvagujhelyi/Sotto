package com.sotto.app.worker

import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.hilt.work.HiltWorker
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.sotto.app.R
import com.sotto.app.domain.repository.MessageRepository
import com.sotto.app.notification.ChatNotificationManager
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.util.concurrent.TimeUnit

/**
 * Fetches the messages a push announced, as an expedited job: Android keeps the app running,
 * with network access, until the job ends, however long a slow phone takes.
 *
 * The push callback used to do this itself, within the few seconds Android gives a push.
 * A freshly installed app on a phone's slow background cores ran past them. Android then
 * froze it and cut its network halfway (the download was done, the confirmation never sent),
 * and the message showed only when the app was opened.
 *
 * BootReceiver queues it too, after a reboot or an app update, for the same reason: the app
 * starts in the background, and messages that arrived meanwhile have no push left to wake it.
 *
 * A fetch that fails at once (no route, a refused connection, a network that's switching) is
 * tried again in the same run, 2 and 3 s later ([QUICK_RETRY_DELAYS_MS]), while the run is young
 * ([QUICK_TRY_WINDOW_MS]); a try includes the HTTP client's own quick retries, so on a test phone
 * with the relay refused it was 2 tries in 12 s. A try that timed out (30 s for a page of messages) isn't followed by
 * another: the run ends rather than keep this queue, and Android's quota of urgent work, for
 * another 30 s.
 *
 * If the tries fail, the retries go to a job of their own ([RETRY_WORK_NAME]), 10 s later, then
 * backing off. They used to wait in this job's queue, from 30 s doubling, and every later push's
 * fetch was queued behind them: messages could wait minutes though their pushes came at once.
 * A retry opens a new connection where the old one timed out: OkHttp pings a connection whose
 * request timed out and stops using it when no answer comes within a second.
 *
 * There's one retry job at a time ([enqueueRetry]), and nothing cancels it: one whose messages a
 * later fetch brought in finds nothing waiting, at the cost of one request. Cancelling it while it
 * fetched stopped it before its confirmation, so the relay sent those messages again.
 */
@HiltWorker
class PushSyncWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val messageRepository: MessageRepository,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val isRetry = inputData.getBoolean(KEY_RETRY, false)
        val failure = fetchWithQuickRetries(
            QUICK_RETRY_DELAYS_MS, QUICK_TRY_WINDOW_MS, { SystemClock.elapsedRealtime() }, { delay(it) },
        ) {
            messageRepository.fetchPendingAndWait()
        }
        if (failure != null) {
            val which = if (isRetry) "retry run ${runAttemptCount + 1}" else "push"
            Log.w(TAG, "Push-triggered fetch failed ($which): ${failure.message}")
        }
        return when (afterFetch(isRetry, failed = failure != null, runAttemptCount, MAX_RETRIES)) {
            AfterFetch.DONE -> Result.success()
            AfterFetch.HAND_TO_RETRY -> {
                // This job ends, so the next push's fetch doesn't queue behind the backoff.
                enqueueRetry(applicationContext)
                Result.success()
            }
            AfterFetch.RETRY_LATER -> Result.retry()
            // What's left comes with the next push (which also connects the socket, whose sign-in
            // fetches) or the hourly check.
            AfterFetch.GIVE_UP -> Result.failure()
        }
    }

    /**
     * Before Android 12, expedited work runs as a foreground service, which needs a notification:
     * the background connection's, silent and out of the status bar.
     */
    override suspend fun getForegroundInfo(): ForegroundInfo = ForegroundInfo(
        NOTIFICATION_ID,
        NotificationCompat.Builder(applicationContext, ChatNotificationManager.CHANNEL_BACKGROUND_CONNECTION)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(applicationContext.getString(R.string.notification_checking_messages))
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setSilent(true)
            .build(),
    )

    companion object {
        private const val TAG = "PushSyncWorker"
        const val WORK_NAME = "push-sync"
        /** The retries of a push's fetch that failed: a queue of their own (see the class comment). */
        const val RETRY_WORK_NAME = "push-sync-retry"
        private const val KEY_RETRY = "retry"
        /**
         * Runs of the retry job after its first, which comes [RETRY_BACKOFF_SECONDS] after the
         * failure: after waits of 10, 20, 40, 80 and 160 s, 6 runs over about 5 minutes.
         */
        const val MAX_RETRIES = 5
        const val RETRY_BACKOFF_SECONDS = 10L
        /** Waits before the second and the third try of one run. */
        val QUICK_RETRY_DELAYS_MS = listOf(2_000L, 3_000L)
        /**
         * No new try starts later than this into a run: tries that fail at once get their quick
         * retries, and after one that timed out (30 s) the retry job takes over.
         */
        const val QUICK_TRY_WINDOW_MS = 10_000L
        private const val NOTIFICATION_ID = 0x0BC02

        /** One fetch, expedited, run as ordinary work when the app is out of expedited quota. */
        fun request(): OneTimeWorkRequest = OneTimeWorkRequestBuilder<PushSyncWorker>()
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .setConstraints(networkNeeded())
            // Only a job Android stopped halfway (out of time, no network) waits before running
            // again: 10 s, not WorkManager's default 30 s, as later pushes queue behind it.
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, RETRY_BACKOFF_SECONDS, TimeUnit.SECONDS)
            .build()

        /**
         * The retries of a failed fetch: not expedited (a delayed job can't be), the first run
         * [RETRY_BACKOFF_SECONDS] after the failure, then backing off from there.
         */
        fun retryRequest(): OneTimeWorkRequest = OneTimeWorkRequestBuilder<PushSyncWorker>()
            .setConstraints(networkNeeded())
            .setInitialDelay(RETRY_BACKOFF_SECONDS, TimeUnit.SECONDS)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, RETRY_BACKOFF_SECONDS, TimeUnit.SECONDS)
            .setInputData(workDataOf(KEY_RETRY to true))
            .build()

        private fun networkNeeded() = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

        /**
         * Queue a fetch for a push. Appended, not kept: a push that arrives while a fetch job
         * runs gets its own fetch after it, so a message that reached the relay after that
         * job read the list isn't left until the next poll. A failed fetch doesn't wait here
         * for its retries (see the class comment); only a job Android stopped halfway waits,
         * 10 s, before it runs again.
         */
        fun enqueue(context: Context) {
            WorkManager.getInstance(context)
                .enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, request())
        }

        /**
         * One retry job at a time: a failure while one waits is covered by it (its next run starts
         * later), and failures can't pile up retries while the relay stays out of reach (a VPN that
         * blocks it while pushes still come). A failure while a retry runs is left to that retry's
         * further runs; if it ends instead (done, or gave up), to the next push (which also connects
         * the socket, whose sign-in fetches) or the hourly check. A finished retry is replaced.
         */
        private fun enqueueRetry(context: Context) {
            WorkManager.getInstance(context)
                .enqueueUniqueWork(RETRY_WORK_NAME, ExistingWorkPolicy.KEEP, retryRequest())
        }
    }
}

/**
 * Run [fetch], and again after each of [delaysMs] while it fails, as long as the next try would
 * start within [windowMs] of the first ([now] in ms). Returns null once a try succeeds, otherwise
 * the last failure. Cancellation isn't a failure: it ends the job.
 */
internal suspend fun fetchWithQuickRetries(
    delaysMs: List<Long>,
    windowMs: Long,
    now: () -> Long,
    sleep: suspend (Long) -> Unit,
    fetch: suspend () -> Unit,
): Exception? {
    val start = now()
    var failure: Exception? = null
    for (attempt in 0..delaysMs.size) {
        if (attempt > 0) {
            val wait = delaysMs[attempt - 1]
            if (now() - start + wait > windowMs) break
            sleep(wait)
        }
        try {
            fetch()
            return null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failure = e
        }
    }
    return failure
}

internal enum class AfterFetch { DONE, HAND_TO_RETRY, RETRY_LATER, GIVE_UP }

/**
 * What a fetch job does once its tries are over. A push's job never waits out a backoff in its
 * own queue: it hands a failure to the retry job.
 */
internal fun afterFetch(isRetry: Boolean, failed: Boolean, runAttemptCount: Int, maxRetries: Int): AfterFetch = when {
    !failed -> AfterFetch.DONE
    !isRetry -> AfterFetch.HAND_TO_RETRY
    runAttemptCount < maxRetries -> AfterFetch.RETRY_LATER
    else -> AfterFetch.GIVE_UP
}
