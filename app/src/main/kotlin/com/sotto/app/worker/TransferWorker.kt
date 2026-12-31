package com.sotto.app.worker

import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.hilt.work.HiltWorker
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.sotto.app.R
import com.sotto.app.domain.repository.MessageRepository
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Moves one file (or HD photo copy) to or from the relay's store in the background
 * (ADR-29): it carries on when the user leaves the chat or the app, survives the process
 * being killed (WorkManager runs it again, and the transfer resumes where it was), and
 * shows its progress in a notification while it runs.
 */
@HiltWorker
class TransferWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val messageRepository: MessageRepository,
    private val activeTransfers: com.sotto.app.connection.ActiveTransfers,
) : CoroutineWorker(context, params) {

    private val messageId get() = inputData.getString(KEY_MESSAGE).orEmpty()
    private val upload get() = inputData.getBoolean(KEY_UP, true)
    private val compress get() = inputData.getBoolean(KEY_COMPRESS, false)
    private val direct get() = inputData.getBoolean(KEY_DIRECT, false)
    private val automatic get() = inputData.getBoolean(KEY_AUTOMATIC, false)

    override suspend fun doWork(): Result = coroutineScope {
        if (messageId.isEmpty()) return@coroutineScope Result.failure()
        // From the background Android may refuse a foreground service; the work still runs.
        runCatching { setForeground(foregroundInfo(null)) }
        val progress = launch {
            var last = -1
            messageRepository.fileProgress.collectLatest { all ->
                val p = all.entries.firstOrNull { it.key.startsWith(messageId) }?.value ?: return@collectLatest
                val percent = (p * 100).toInt()
                if (percent != last && (percent - last >= 5 || percent < last || percent == 100)) {
                    last = percent
                    runCatching { setForeground(foregroundInfo(percent)) }
                }
            }
        }
        try {
            when {
                // A send may go phone to phone, and a direct receive is one: their handshake comes
                // over the relay socket, which stays open meanwhile (ActiveTransfers).
                direct -> activeTransfers.during { messageRepository.receiveDirect(messageId) }
                // Failing takes the upload that waits for it away: left there, it would keep a retry from starting.
                compress -> if (!messageRepository.compressVideo(messageId)) return@coroutineScope Result.failure()
                upload -> activeTransfers.during { messageRepository.finishSend(messageId) }
                else -> messageRepository.downloadFile(messageId, automatic)
            }
            Result.success()
        } catch (e: Exception) {
            // Stopped by WorkManager (constraints, quota, the app stopped): it runs again later.
            // A timeout inside the transfer leaves the job active and is a failure like any other.
            ensureActive()
            // The user cancelled the send (cancelSend), which sees to its message: not a failure.
            if (upload && e is kotlinx.coroutines.CancellationException && e !is kotlinx.coroutines.TimeoutCancellationException) {
                return@coroutineScope Result.failure()
            }
            Log.w(TAG, "Transfer failed (attempt ${runAttemptCount + 1}): ${e.message}")
            // The relay said no for good (no storage, too large, allowance used up): no retries.
            // A direct transfer that failed has said so; the store is the fallback, not a retry.
            // A contact whose Sotto is too old has to update first.
            // One nobody tapped gets one try: waiting to try again, it would keep a tap from starting it.
            val final = direct || automatic || e is com.sotto.app.data.media.FileTooLargeException ||
                (e is com.sotto.app.data.media.VideoNotCompressedException && !e.again) || e is com.sotto.app.domain.repository.PrekeysMissingException || (e is com.sotto.app.data.remote.ApiHttpException && isFinal(e))
            if (!final && runAttemptCount < MAX_RETRIES) {
                Result.retry()
            } else {
                if (direct) Unit else if (upload) messageRepository.markSendFailed(messageId) else messageRepository.markDownloadFailed(messageId)
                Result.failure()
            }
        } finally {
            progress.cancel()
        }
    }

    override suspend fun getForegroundInfo(): ForegroundInfo = foregroundInfo(null)

    private fun foregroundInfo(percent: Int?): ForegroundInfo {
        val context = applicationContext
        NotificationManagerCompat.from(context).createNotificationChannel(
            NotificationChannelCompat.Builder(CHANNEL, NotificationManagerCompat.IMPORTANCE_LOW)
                .setName(context.getString(R.string.chat_transfer_channel))
                .setDescription(context.getString(R.string.chat_transfer_channel_description))
                .build(),
        )
        val notification = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(if (upload) R.string.chat_transfer_sending else R.string.chat_transfer_receiving))
            .setProgress(100, percent ?: 0, percent == null)
            .setOngoing(true)
            .setSilent(true)
            .build()
        val id = NOTIFICATION_BASE + (messageId.hashCode() and 0xffff)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(id, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(id, notification)
        }
    }

    companion object {
        private const val TAG = "TransferWorker"
        private const val KEY_MESSAGE = "message"
        private const val KEY_UP = "up"
        private const val KEY_COMPRESS = "compress"
        private const val KEY_DIRECT = "direct"
        private const val KEY_AUTOMATIC = "automatic"
        private const val CHANNEL = "file_transfers"
        private const val NOTIFICATION_BASE = 0x0F000
        private const val MAX_RETRIES = 4
        private val PERMANENT = setOf(400, 403, 404, 413, 503, 507)
        private val MONTHLY = setOf("attachment_monthly_limit", "attachment_relay_monthly_limit")

        /** A refusal that won't change by trying again soon (a short rate limit will). */
        fun isFinal(e: com.sotto.app.data.remote.ApiHttpException): Boolean =
            e.status in PERMANENT || (e.status == 429 && e.message in MONTHLY)

        fun workName(messageId: String, up: Boolean) = "transfer-${if (up) "up" else "down"}-$messageId"
    }
}

/** Queues file transfers as [TransferWorker]s, one per message and direction. */
@Singleton
class FileTransfers @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    /** A video still to be compressed is, first: a job of its own, as that needs no network and mustn't start over when it drops. */
    fun upload(messageId: String) {
        val upload = request(messageId, up = true)
        val name = TransferWorker.workName(messageId, up = true)
        val manager = WorkManager.getInstance(context)
        if (java.io.File(com.sotto.app.data.media.QueuedVideos.folder(context), messageId).exists()) {
            manager.beginUniqueWork(name, ExistingWorkPolicy.KEEP, request(messageId, up = true, compress = true)).then(upload).enqueue()
        } else {
            manager.enqueueUniqueWork(name, ExistingWorkPolicy.KEEP, upload)
        }
    }

    /** [automatic]: nobody tapped it, so it first checks that it may still come by itself, and isn't tried again. */
    fun download(messageId: String, automatic: Boolean = false) = enqueue(messageId, up = false, automatic = automatic)

    /** Stops this message's upload, queued or running (its file got there another way). */
    fun cancelUpload(messageId: String) {
        WorkManager.getInstance(context).cancelUniqueWork(TransferWorker.workName(messageId, up = true))
    }

    /** Takes a file offered phone to phone (a direct transfer). */
    fun receiveDirect(messageId: String) = enqueue(messageId, up = false, direct = true)

    private fun enqueue(messageId: String, up: Boolean, direct: Boolean = false, automatic: Boolean = false) {
        WorkManager.getInstance(context)
            .enqueueUniqueWork(TransferWorker.workName(messageId, up) + if (direct) "-direct" else "", ExistingWorkPolicy.KEEP, request(messageId, up, direct, automatic))
    }

    private fun request(messageId: String, up: Boolean, direct: Boolean = false, automatic: Boolean = false, compress: Boolean = false) =
        OneTimeWorkRequestBuilder<TransferWorker>()
            .setInputData(workDataOf("message" to messageId, "up" to up, "direct" to direct, "automatic" to automatic, "compress" to compress))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(if (compress) NetworkType.NOT_REQUIRED else NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()

    /** Whether a transfer for [messageId] is queued or running (blocking: call off the main thread). */
    fun isQueued(messageId: String, up: Boolean): Boolean = runCatching {
        WorkManager.getInstance(context).getWorkInfosForUniqueWork(TransferWorker.workName(messageId, up)).get()
            .any { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.RUNNING || it.state == WorkInfo.State.BLOCKED }
    }.getOrDefault(false)
}
