package com.sotto.app.worker

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.sotto.app.crypto.KeyManager
import com.sotto.app.data.local.dao.MessageDao
import com.sotto.app.di.DatabaseModule
import com.sotto.app.domain.repository.MessageRepository
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@HiltWorker
class SyncWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val messageRepository: MessageRepository,
    private val messageDao: MessageDao,
    private val keyManager: KeyManager,
    private val prekeyManager: com.sotto.app.crypto.PrekeyManager,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val result = try {
            // Fetch any pending messages from the server
            messageRepository.fetchPendingFromServer()

            // Clean up expired messages
            messageRepository.deleteExpiredMessages()

            Result.success()
        } catch (_: Exception) {
            if (runAttemptCount < MAX_RETRIES) {
                Result.retry()
            } else {
                Result.failure()
            }
        }
        // A look once a day, a new set once a week. The next run tries again.
        try {
            prekeyManager.refresh()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
        }
        learnDatabaseKey()
        return result
    }

    /**
     * The database's key, if no start of Sotto has lasted long enough to learn it yet
     * (DatabaseModule.learnKeyIfUnknown: it starts 10 s in and takes seconds). On a phone that
     * mostly runs Sotto for a push and ends it soon after, that could be never; this job is
     * given the time. Once the key is known this is one small read, without the wait. The
     * sync's result waits for it: nothing reads that result but WorkManager's own bookkeeping.
     */
    private suspend fun learnDatabaseKey() {
        try {
            // Known already (the usual case): no wait, nothing to do.
            if (!withContext(Dispatchers.IO) { DatabaseModule.keyToLearn(applicationContext, keyManager) }) return
            // Not in the first seconds of the app's life: a push may have started it for a
            // call, and this job can run right at a start (a sync that was due).
            val age = android.os.SystemClock.elapsedRealtime() - android.os.Process.getStartElapsedRealtime()
            if (age < DatabaseModule.LEARN_DELAY_MS) kotlinx.coroutines.delay(DatabaseModule.LEARN_DELAY_MS - age)
            withContext(Dispatchers.Default) { DatabaseModule.learnKeyIfUnknown(applicationContext, keyManager) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            // The passphrase stays in use; the next run tries again.
        }
    }

    companion object {
        const val MAX_RETRIES = 5
    }
}
