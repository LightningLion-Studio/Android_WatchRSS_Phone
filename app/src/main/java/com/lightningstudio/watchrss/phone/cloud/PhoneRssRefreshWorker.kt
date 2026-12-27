package com.lightningstudio.watchrss.phone.cloud

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.lightningstudio.watchrss.phone.PhoneCompanionApplication
import com.lightningstudio.watchrss.phone.privacy.PhonePrivacyConsentStore
import com.lightningstudio.watchrss.phone.account.AppAccessState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.TimeUnit

class PhoneRssRefreshWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val app = applicationContext as PhoneCompanionApplication
        val consent = PhonePrivacyConsentStore(app)
        fun allowed() = consent.hasRequiredConsent() && consent.isOobeComplete()
        if (!allowed()) return@withContext Result.success()
        val retry = try {
            serial.withLock {
                withTimeoutOrNull(30_000) { app.awaitAccountInitialization() } ?: return@withLock true
                val container = app.container
                if (!allowed() || !container.accountRepository.hasUsableSession) return@withLock false
                withTimeoutOrNull(30_000) {
                    container.appAccessCoordinator.state.first { it !is AppAccessState.Loading }
                } ?: return@withLock true
                if (!container.appAccessCoordinator.isAuthorized) return@withLock true
                container.refreshBackgroundRss(inputData.getBoolean(EMPTY_ONLY, false), ::allowed)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            true
        }
        when {
            !retry -> Result.success()
            runAttemptCount < 4 -> Result.retry()
            else -> Result.failure()
        }
    }

    companion object {
        private const val PERIODIC = "watchrss-rss-inventory-6h"
        private const val CATCH_UP = "watchrss-rss-empty"
        private const val EMPTY_ONLY = "emptyOnly"
        private val serial = Mutex()
        private fun constraints(policy: CloudNetworkPolicy) = Constraints.Builder()
            .setRequiredNetworkType(if (policy == CloudNetworkPolicy.ANY_NETWORK) NetworkType.CONNECTED else NetworkType.UNMETERED)
            .setRequiresCharging(policy == CloudNetworkPolicy.WIFI_AND_CHARGING)
            .build()

        internal fun periodic(policy: CloudNetworkPolicy) =
            PeriodicWorkRequestBuilder<PhoneRssRefreshWorker>(6, TimeUnit.HOURS)
                .setConstraints(constraints(policy))
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES)
                .build()

        internal fun catchUp(policy: CloudNetworkPolicy) =
            OneTimeWorkRequestBuilder<PhoneRssRefreshWorker>()
                .setInputData(androidx.work.workDataOf(EMPTY_ONLY to true))
                .setConstraints(constraints(policy))
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES)
                .build()

        fun schedule(context: Context, policy: CloudNetworkPolicy) {
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.UPDATE, periodic(policy))
        }

        fun fillEmpty(context: Context, policy: CloudNetworkPolicy) {
            WorkManager.getInstance(context).enqueueUniqueWork(CATCH_UP, ExistingWorkPolicy.KEEP, catchUp(policy))
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context).apply {
                cancelUniqueWork(PERIODIC)
                cancelUniqueWork(CATCH_UP)
            }
        }
    }
}
