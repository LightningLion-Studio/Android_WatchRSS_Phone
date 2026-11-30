package com.lightningstudio.watchrss.phone.syncv3

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.lightningstudio.watchrss.phone.PhoneCompanionApplication
import kotlinx.coroutines.CancellationException

class SyncV3RepackWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val container = (applicationContext as PhoneCompanionApplication).container
        if (!container.accountRepository.hasUsableSession || !container.appAccessCoordinator.isAuthorized)
            return Result.success()
        return try {
            if (container.cloudSyncService.repackSyncV3()) Result.success() else Result.retry()
        } catch (error: CancellationException) {
            throw error
        } catch (error: SyncV3HttpError) {
            if (error.status in setOf(401, 403, 426)) Result.failure() else Result.retry()
        } catch (_: Exception) {
            Result.retry()
        }
    }

    companion object {
        internal const val NAME = "watchrss-sync-v3-repack"
        internal fun constraints(): Constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED).build()

        internal fun schedule(context: Context) {
            WorkManager.getInstance(context).enqueueUniqueWork(NAME, ExistingWorkPolicy.KEEP,
                OneTimeWorkRequestBuilder<SyncV3RepackWorker>().setConstraints(constraints()).build())
        }
    }
}
