package app.mobile.chats

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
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

    /** The same two for the replies in the channel's threads (UL-1046). */
    fun scheduleReplies(channelId: String)

    fun resumeReplies(channelId: String)

    fun cancelAll()
}

/**
 * The send queue on WorkManager (UL-517): one unique chain per channel, so a channel's messages go
 * out one after another in the order written, only with a network, with exponential backoff.
 *
 * APPEND_OR_REPLACE rather than KEEP: with KEEP, a message written while a worker is finishing its
 * last pass would be left with no worker at all. An appended worker that finds nothing pending ends
 * at once.
 *
 * The only pass outside of it is that of a closed channel which opens again ([MessageRepository.sendAtOpening]). This has no "run now":
 * another request waits behind the one that pauses, and REPLACE would cancel a pass and count the attempts anew.
 *
 * The replies of a channel have a chain of their own: their worker waits out a pause of the server and a slow disk, and no
 * message waits behind it.
 */
@Singleton
class WorkManagerSendScheduler @Inject constructor(@ApplicationContext private val context: Context) : SendScheduler {
    override fun schedule(channelId: String) = enqueue<SendMessagesWorker>("send:$channelId", channelId, ExistingWorkPolicy.APPEND_OR_REPLACE)

    // Reconnects would only lengthen a chain that waits for its next attempt.
    override fun resume(channelId: String) = enqueue<SendMessagesWorker>("send:$channelId", channelId, ExistingWorkPolicy.KEEP)

    override fun scheduleReplies(channelId: String) = enqueue<SendRepliesWorker>("replies:$channelId", channelId, ExistingWorkPolicy.APPEND_OR_REPLACE)

    override fun resumeReplies(channelId: String) = enqueue<SendRepliesWorker>("replies:$channelId", channelId, ExistingWorkPolicy.KEEP)

    private inline fun <reified W : ListenableWorker> enqueue(chain: String, channelId: String, policy: ExistingWorkPolicy) {
        val request = OneTimeWorkRequestBuilder<W>()
            .setInputData(workDataOf(SendMessagesWorker.CHANNEL_ID to channelId))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_SECONDS, TimeUnit.SECONDS)
            .addTag(TAG)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(chain, policy, request)
    }

    override fun cancelAll() {
        WorkManager.getInstance(context).cancelAllWorkByTag(TAG)
    }

    private companion object {
        const val TAG = "send-messages"
        const val BACKOFF_SECONDS = 10L
    }
}

/** Sends a channel's pending messages; a network or server failure retries later. */
@HiltWorker
class SendMessagesWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val messages: MessageRepository,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val channelId = inputData.getString(CHANNEL_ID) ?: return Result.success()
        // Done also when it gave up, so a worker appended behind this one still runs.
        return when (messages.drain(channelId, last = runAttemptCount + 1 >= MAX_ATTEMPTS)) {
            DrainResult.Done -> Result.success()
            DrainResult.Retry -> Result.retry()
        }
    }

    companion object {
        const val CHANNEL_ID = "channelId"

        /** With 10 s exponential backoff, about 20 minutes of trying before giving up. */
        const val MAX_ATTEMPTS = 8
    }
}

/** Has [ThreadWork] send the replies of a channel that wait on the disk (UL-1046), with the attempts of [SendMessagesWorker]. */
@HiltWorker
class SendRepliesWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val threads: ThreadWork,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val channelId = inputData.getString(SendMessagesWorker.CHANNEL_ID) ?: return Result.success()
        return when (threads.sendReplies(channelId, last = runAttemptCount + 1 >= SendMessagesWorker.MAX_ATTEMPTS)) {
            DrainResult.Done -> Result.success()
            DrainResult.Retry -> Result.retry()
        }
    }
}
