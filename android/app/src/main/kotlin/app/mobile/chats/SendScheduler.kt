package app.mobile.chats

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/** Runs the send queue of a channel in the background, surviving the app being closed. */
interface SendScheduler {
    fun schedule(channelId: String)

    /** For messages that may have no worker: one that is there already is left as it is. */
    fun resume(channelId: String)

    fun cancelAll()
}

/**
 * The send queue on WorkManager (UL-517): one unique chain per channel, so a channel's messages go
 * out one after another in the order written, only with a network, with exponential backoff.
 *
 * APPEND_OR_REPLACE rather than KEEP: with KEEP, a message written while a worker is finishing its
 * last pass would be left with no worker at all. An appended worker that finds nothing pending ends
 * at once.
 */
@Singleton
class WorkManagerSendScheduler @Inject constructor(@ApplicationContext private val context: Context) : SendScheduler {
    override fun schedule(channelId: String) = enqueue(channelId, ExistingWorkPolicy.APPEND_OR_REPLACE)

    // Reconnects would only lengthen a chain that waits for its next attempt.
    override fun resume(channelId: String) = enqueue(channelId, ExistingWorkPolicy.KEEP)

    private fun enqueue(channelId: String, policy: ExistingWorkPolicy) {
        val request = OneTimeWorkRequestBuilder<SendMessagesWorker>()
            .setInputData(workDataOf(SendMessagesWorker.CHANNEL_ID to channelId))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_SECONDS, TimeUnit.SECONDS)
            .addTag(TAG)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork("send:$channelId", policy, request)
    }

    override fun cancelAll() {
        WorkManager.getInstance(context).cancelAllWorkByTag(TAG)
    }

    private companion object {
        const val TAG = "send-messages"
        const val BACKOFF_SECONDS = 10L
    }
}

/** Sends a channel's pending messages, and the replies in its threads; a network or server failure retries later. */
@HiltWorker
class SendMessagesWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val messages: MessageRepository,
    private val threads: ThreadWork,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val channelId = inputData.getString(CHANNEL_ID) ?: return Result.success()
        val last = runAttemptCount + 1 >= MAX_ATTEMPTS
        // Neither waits for the other: a message that the server does not take now says nothing of a reply.
        val results = listOf(messages.drain(channelId, last), threads.sendReplies(channelId, last))
        // Done also when it gave up, so a worker appended behind this one still runs.
        return if (DrainResult.Retry in results) Result.retry() else Result.success()
    }

    companion object {
        const val CHANNEL_ID = "channelId"

        /** With 10 s exponential backoff, about 20 minutes of trying before giving up. */
        const val MAX_ATTEMPTS = 8
    }
}
