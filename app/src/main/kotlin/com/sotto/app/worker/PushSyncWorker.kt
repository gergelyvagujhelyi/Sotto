package com.sotto.app.worker

import android.content.Context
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
 * A fetch that fails is tried again in the same run, twice ([QUICK_RETRY_DELAYS_MS]): the likely
 * failure is a connection that died while the app was frozen, and the next try opens a new one.
 * If those fail too, the retries go to a job of their own ([RETRY_WORK_NAME]), backing off from
 * 10 s. They used to wait in this job's queue, from 30 s doubling, and every later push's fetch
 * was queued behind them: messages could wait minutes though their pushes came at once.
 */
@HiltWorker
class PushSyncWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val messageRepository: MessageRepository,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val isRetry = inputData.getBoolean(KEY_RETRY, false)
        val failure = fetchWithQuickRetries(QUICK_RETRY_DELAYS_MS, { delay(it) }) {
            messageRepository.fetchPendingAndWait()
        }
        if (failure != null) {
            val which = if (isRetry) "retry run ${runAttemptCount + 1}" else "push"
            Log.w(TAG, "Push-triggered fetch failed ($which): ${failure.message}")
        }
        return when (afterFetch(isRetry, failed = failure != null, runAttemptCount, MAX_RETRIES)) {
            AfterFetch.DONE -> Result.success()
            AfterFetch.DONE_CANCEL_RETRIES -> {
                // Everything that was waiting is in: a retry still backing off has nothing to do.
                WorkManager.getInstance(applicationContext).cancelUniqueWork(RETRY_WORK_NAME)
                Result.success()
            }
            AfterFetch.HAND_TO_RETRY -> {
                // This job ends, so the next push's fetch doesn't queue behind the backoff.
                enqueueRetry(applicationContext)
                Result.success()
            }
            AfterFetch.RETRY_LATER -> Result.retry()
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
         * failure: waits of 10, 20, 40, 80 and 160 s.
         */
        const val MAX_RETRIES = 5
        const val RETRY_BACKOFF_SECONDS = 10L
        /** Waits before the second and the third try of one run. */
        val QUICK_RETRY_DELAYS_MS = listOf(1_000L, 3_000L)
        private const val NOTIFICATION_ID = 0x0BC02

        /** One fetch, expedited, run as ordinary work when the app is out of expedited quota. */
        fun request(): OneTimeWorkRequest = OneTimeWorkRequestBuilder<PushSyncWorker>()
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .setConstraints(networkNeeded())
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
         * job read the list isn't left until the next poll. A job in this queue is always
         * running or about to: none waits out a backoff here (see the class comment).
         */
        fun enqueue(context: Context) {
            WorkManager.getInstance(context)
                .enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, request())
        }

        /** A newer failure starts the retries over, from 10 s. */
        private fun enqueueRetry(context: Context) {
            WorkManager.getInstance(context)
                .enqueueUniqueWork(RETRY_WORK_NAME, ExistingWorkPolicy.REPLACE, retryRequest())
        }
    }
}

/**
 * Run [fetch], and again after each of [delaysMs] while it fails. Returns null once a try
 * succeeds, otherwise the last failure. Cancellation isn't a failure: it ends the job.
 */
internal suspend fun fetchWithQuickRetries(
    delaysMs: List<Long>,
    sleep: suspend (Long) -> Unit,
    fetch: suspend () -> Unit,
): Exception? {
    var failure: Exception? = null
    for (attempt in 0..delaysMs.size) {
        if (attempt > 0) sleep(delaysMs[attempt - 1])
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

internal enum class AfterFetch { DONE, DONE_CANCEL_RETRIES, HAND_TO_RETRY, RETRY_LATER, GIVE_UP }

/**
 * What a fetch job does once its tries are over. A push's job never waits out a backoff in its
 * own queue: it hands a failure to the retry job, and its success makes that job unnecessary.
 */
internal fun afterFetch(isRetry: Boolean, failed: Boolean, runAttemptCount: Int, maxRetries: Int): AfterFetch = when {
    !isRetry && !failed -> AfterFetch.DONE_CANCEL_RETRIES
    !isRetry -> AfterFetch.HAND_TO_RETRY
    !failed -> AfterFetch.DONE
    runAttemptCount < maxRetries -> AfterFetch.RETRY_LATER
    else -> AfterFetch.GIVE_UP
}
