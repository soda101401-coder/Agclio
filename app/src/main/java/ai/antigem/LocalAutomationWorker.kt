package ai.antigem

import ai.antigem.data.automation.LocalAutomationScheduler
import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** No prompt or account data in WorkManager. The main-process ledger is authoritative. */
class LocalAutomationWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            LocalAutomationScheduler.drainOne(applicationContext)
            Result.success()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            LocalAutomationScheduler.initialize(applicationContext)
            if (runAttemptCount < 2) Result.retry() else Result.failure()
        }
    }

    companion object {
        fun enqueue(context: Context, done: () -> Unit) {
            val request = OneTimeWorkRequestBuilder<LocalAutomationWorker>()
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .build()
            val op = WorkManager.getInstance(context).enqueueUniqueWork(
                "agclio.local.automation", ExistingWorkPolicy.APPEND_OR_REPLACE, request
            )
            op.result.addListener({
                if (runCatching { op.result.get() }.isFailure) {
                    LocalAutomationScheduler.initialize(context, done = done)
                } else done()
            }, context.mainExecutor)
        }
    }
}
